package io.floci.cli.commands.config;

import com.fasterxml.jackson.databind.JsonNode;
import io.floci.cli.ProductProfile;
import io.floci.cli.doctor.checks.ImageVersionCheck;
import io.floci.cli.update.Version;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What {@code config validate} finds in a Compose file. It reads the parsed document and looks
 * at each matching service that runs the product's emulator, so a port or a volume on some other
 * service is never taken for the emulator's.
 */
public final class ComposeCheck {

    /** The directory the emulator keeps its state in, inside the container. */
    static final String DATA_DIR = "/app/data";

    private ComposeCheck() {}

    /**
     * The findings for one file. {@code service} is the Compose service that was checked, or null
     * when none could be told apart as the emulator's.
     */
    public record Report(String service, List<String> errors, List<String> warnings, List<Report> services) {
        public Report(String service, List<String> errors, List<String> warnings) {
            this(service, errors, warnings, List.of());
        }

        public Report {
            errors = List.copyOf(errors);
            warnings = List.copyOf(warnings);
            services = List.copyOf(services);
        }

        public boolean valid() {
            return errors.isEmpty();
        }
    }

    /** Where the emulator looks for the Docker socket, inside the container. */
    static final String DOCKER_SOCK = "/var/run/docker.sock";

    /**
     * A volume entry, from either the short {@code src:dst[:mode]} or the long form. {@code bind}
     * is true when the source is a path on the host rather than a named volume.
     */
    record Mount(String source, String target, boolean readOnly, boolean bind, boolean temporary) {}

    /**
     * @param baseDir the Compose file's directory, against which relative bind sources resolve
     */
    public static Report analyze(JsonNode compose, ProductProfile profile, boolean dockerSockRequired,
                                 String dockerSockNeededFor, Path baseDir) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        JsonNode services = compose.path("services");
        if (!services.isObject() || services.isEmpty()) {
            errors.add("No services found: a Compose file needs a 'services' section with the "
                    + profile.displayName() + " service in it");
            return new Report(null, errors, warnings);
        }

        String ghcrImage = "ghcr.io/floci-io/" + profile.image().substring(profile.image().indexOf('/') + 1);
        List<Map.Entry<String, JsonNode>> found = new ArrayList<>();
        for (Map.Entry<String, JsonNode> service : services.properties()) {
            String repository = repositoryOf(service.getValue().path("image").asText(""));
            if (repository.contains("$")) {
                warnings.add(service.getKey() + ": Image repository is unresolved; cannot determine whether it runs "
                        + profile.displayName());
            }
            if (repository.equals(profile.image()) || repository.equals("docker.io/" + profile.image())
                    || repository.equals(ghcrImage)) found.add(service);
        }
        if (found.isEmpty()) {
            warnings.add(profile.displayName() + " image reference not detected: ensure your service uses "
                    + profile.image() + " or " + ghcrImage);
            if (services.size() != 1) return new Report(null, errors, warnings);
            found.add(services.properties().iterator().next());
        }
        List<Report> reports = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : found) {
            reports.add(analyzeService(entry.getKey(), entry.getValue(), profile, dockerSockRequired,
                    dockerSockNeededFor, baseDir));
        }
        boolean multiple = reports.size() > 1;
        for (Report report : reports) {
            String prefix = multiple ? report.service() + ": " : "";
            report.errors().forEach(error -> errors.add(prefix + error));
            report.warnings().forEach(warning -> warnings.add(prefix + warning));
        }
        return new Report(reports.getFirst().service(), errors, warnings, multiple ? reports : List.of());
    }

    private static Report analyzeService(String name, JsonNode service, ProductProfile profile,
                                         boolean dockerSockRequired, String dockerSockNeededFor, Path baseDir) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Mount> mounts = mounts(service.path("volumes"));
        mounts.addAll(tmpfsMounts(service.path("tmpfs")));
        Map<String, String> environment = environment(service.path("environment"));
        int port = profile.defaultPort();

        // The container side is what the emulator opens; the host side may be any socket (Podman's,
        // a rootless Docker's), so only the target is checked.
        if (mounts.stream().noneMatch(m -> !m.temporary() && DOCKER_SOCK.equals(stripTrailingSlash(m.target())))) {
            (dockerSockRequired ? errors : warnings)
                    .add("Missing " + DOCKER_SOCK + " volume mount — required for " + dockerSockNeededFor);
        }

        // With host networking the container's ports are the host's; there is nothing to map.
        if (!"host".equals(service.path("network_mode").asText("")) && !publishes(service.path("ports"), port)) {
            if (unresolvedPort(service.path("ports"), port)) {
                warnings.add("Port mapping for " + port + " is unresolved: validate the rendered Compose configuration");
            } else errors.add("No port mapping for " + port + " found — " + profile.displayName() + " listens on " + port
                    + " inside the container; map any host port to it, for example \"" + port + ":" + port + "\"");
        }

        checkStorage(service, environment, mounts, profile, baseDir, errors, warnings);

        String tag = tagOf(service.path("image").asText(""));
        // The minimum is the AWS emulator's; the other emulators are versioned on their own lines.
        if ("aws".equals(profile.name()) && Version.isValid(tag)
                && !ImageVersionCheck.meetsMinimum(tag, ImageVersionCheck.MIN_VERSION)) {
            warnings.add("Image tag " + tag + " is older than " + ImageVersionCheck.MIN_VERSION
                    + ", the oldest version this CLI supports — use a newer tag");
        }

        return new Report(name, errors, warnings);
    }

    private static void checkStorage(JsonNode service, Map<String, String> environment, List<Mount> mounts,
                                     ProductProfile profile, Path baseDir, List<String> errors, List<String> warnings) {
        JsonNode envFile = service.path("env_file");
        boolean hasEnvFile = !envFile.isMissingNode() && !envFile.isNull()
                && !(envFile.isArray() && envFile.isEmpty())
                && !(envFile.isTextual() && envFile.asText().isBlank());
        String storageVar = profile.envVar("STORAGE_MODE");
        String mode = setting(environment, storageVar, hasEnvFile ? null : "memory");
        String dataPath = setting(environment, profile.envVar("STORAGE_PERSISTENT_PATH"), hasEnvFile ? null : DATA_DIR);
        // Relative paths depend on the image's working directory, which this file cannot tell us.
        if (dataPath == null || !dataPath.startsWith("/")) return;
        String path = normalizedContainerPath(dataPath);
        if (path == null) return;
        Mount data = mounts.stream().filter(m -> covers(m.target(), path))
                .max(Comparator.comparingInt(m -> normalizedContainerPath(m.target()).length())).orElse(null);
        boolean writes = diskBacked(mode);
        boolean memoryOnly = "memory".equals(mode);
        boolean uncertainMount = mounts.stream().anyMatch(m -> m.target().contains("$"));
        String overridePrefix = profile.envVar("STORAGE_SERVICES_");
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (!"gcp".equals(profile.name()) && entry.getKey().startsWith(overridePrefix) && entry.getKey().endsWith("_MODE")) {
                String override = setting(environment, entry.getKey(), null);
                writes |= diskBacked(override);
                memoryOnly &= "memory".equals(override);
            }
        }
        if (data != null && memoryOnly) {
            warnings.add("A volume is mounted at " + path + " but " + storageVar
                    + " is 'memory' (or unset): memory-backed state changes are not persisted"
                    + (hasEnvFile ? ". Per-service settings from env_file may differ" : ""));
        }
        if (data == null && writes && !uncertainMount) {
            warnings.add("Disk-backed storage is enabled but nothing is mounted at " + path
                    + ": the state is lost when the container is removed");
        }
        // An unresolved target may shadow the selected mount with a more-specific one.
        if (data != null && !uncertainMount) {
            if (data.temporary() && writes) {
                warnings.add("The data path " + path + " uses a temporary tmpfs mount: state is lost when the container stops");
            }
            if (data.readOnly() && writes) {
                errors.add("The volume at " + path + " is mounted read-only: the emulator cannot save its state there");
            }
            String notADirectory = fileWhereADirectoryIsNeeded(data, path, baseDir);
            if (notADirectory != null) {
                errors.add("The volume at " + path + " is bound to " + notADirectory + ", which is a file, not a directory");
            }
        }
    }

    private static boolean diskBacked(String mode) {
        return "persistent".equals(mode) || "hybrid".equals(mode) || "wal".equals(mode);
    }

    /** Unknown substitutions and host pass-through values must not be mistaken for defaults. */
    private static String setting(Map<String, String> environment, String key, String fallback) {
        if (!environment.containsKey(key)) return fallback;
        String value = environment.get(key);
        return value == null || value.isBlank() || value.contains("$") ? null : value.strip();
    }

    private static boolean covers(String target, String path) {
        if (!target.startsWith("/") || target.contains("$")) return false;
        String normalized = normalizedContainerPath(target);
        return normalized != null && (path.equals(normalized) || path.startsWith(normalized.endsWith("/") ? normalized : normalized + "/"));
    }

    /** The target is a Linux path, even when this CLI runs on Windows. */
    private static String normalizedContainerPath(String path) {
        if (path.indexOf('\0') >= 0) return null;
        Deque<String> parts = new ArrayDeque<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!parts.isEmpty()) parts.removeLast();
            } else {
                parts.addLast(part);
            }
        }
        return "/" + String.join("/", parts);
    }

    /** {@code registry/name:tag@digest} without its tag and digest. */
    public static String repositoryOf(String image) {
        String reference = image.strip();
        int digest = outsideDelimiter(reference, '@');
        if (digest >= 0) reference = reference.substring(0, digest);
        int colon = outsideDelimiter(reference, ':');
        // A colon before the last slash is a registry port, not a tag.
        return colon > outsideDelimiter(reference, '/') ? reference.substring(0, colon) : reference;
    }

    /** The tag of an image reference, or an empty string when it has none. */
    public static String tagOf(String image) {
        String reference = image.strip();
        int digest = outsideDelimiter(reference, '@');
        if (digest >= 0) reference = reference.substring(0, digest);
        int colon = outsideDelimiter(reference, ':');
        return colon > outsideDelimiter(reference, '/') ? reference.substring(colon + 1) : "";
    }

    /** Colons/slashes inside Compose expressions belong to their value, not to the reference syntax. */
    private static int outsideDelimiter(String text, char delimiter) {
        int depth = 0;
        int last = -1;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '$' && i + 1 < text.length() && text.charAt(i + 1) == '{') {
                depth++;
                i++;
            } else if (current == '}' && depth > 0) {
                depth--;
            } else if (depth == 0 && current == delimiter) {
                last = i;
            }
        }
        return last;
    }

    private static boolean unresolvedPort(JsonNode ports, int port) {
        for (JsonNode entry : ports) {
            String text = entry.asText("").strip();
            int slash = outsideDelimiter(text, '/');
            String protocol = entry.isObject() ? entry.path("protocol").asText("")
                    : slash < 0 ? "" : text.substring(slash + 1);
            if (slash >= 0) text = text.substring(0, slash);
            String target = entry.isObject() ? entry.path("target").asText("")
                    : text.substring(outsideDelimiter(text, ':') + 1);
            if (isTcp(protocol) && target.contains("$")) return true;
            if (protocol.contains("$") && (target.contains("$") || inRange(target, port))) return true;
        }
        return false;
    }

    /**
     * Whether one of a service's {@code ports} entries reaches {@code port} inside the container,
     * whatever the host side is: {@code 4566}, {@code "4566:4566"}, {@code "5566:4566"},
     * {@code "127.0.0.1:5566:4566/tcp"}, a range that contains it, or the long form's {@code target}.
     */
    public static boolean publishes(JsonNode ports, int port) {
        for (JsonNode entry : ports) {
            if (entry.isObject()) {
                if (entry.path("target").asInt(-1) == port && isTcp(entry.path("protocol").asText(""))) return true;
                continue;
            }
            String text = entry.asText("").strip();
            int slash = outsideDelimiter(text, '/');
            String protocol = slash >= 0 ? text.substring(slash + 1) : "";
            if (slash >= 0) text = text.substring(0, slash);
            String container = text.substring(outsideDelimiter(text, ':') + 1);
            if (isTcp(protocol) && inRange(container, port)) return true;
        }
        return false;
    }

    // The emulator's endpoint is HTTP: a UDP mapping of the same number does not reach it. An
    // entry without a protocol is TCP, as Compose reads it.
    private static boolean isTcp(String protocol) {
        return protocol.isBlank() || "tcp".equalsIgnoreCase(protocol.strip());
    }

    private static boolean inRange(String spec, int port) {
        try {
            int dash = spec.indexOf('-');
            if (dash < 0) return Integer.parseInt(spec.strip()) == port;
            return Integer.parseInt(spec.substring(0, dash).strip()) <= port
                    && port <= Integer.parseInt(spec.substring(dash + 1).strip());
        } catch (NumberFormatException e) {
            return false; // a ${VARIABLE} or something else that is not a number
        }
    }

    static List<Mount> mounts(JsonNode volumes) {
        List<Mount> mounts = new ArrayList<>();
        for (JsonNode entry : volumes) {
            if (entry.isObject()) {
                // In the long form the type says what the source is; a bind's is a host path
                // even when it is a bare name like 'data'.
                mounts.add(new Mount(entry.path("source").asText(""), entry.path("target").asText(""),
                        entry.path("read_only").asBoolean(false), "bind".equals(entry.path("type").asText("")),
                        "tmpfs".equals(entry.path("type").asText(""))));
                continue;
            }
            String text = entry.asText("");
            // A Windows source (C:\data:/app/data) has a colon of its own after the drive letter.
            int from = startsWithDrive(text) ? 2 : 0;
            int first = text.indexOf(':', from);
            if (first < 0) {
                mounts.add(new Mount("", text, false, false, false)); // an anonymous volume: only the container path
                continue;
            }
            String source = text.substring(0, first);
            String rest = text.substring(first + 1);
            int second = rest.indexOf(':');
            String target = second < 0 ? rest : rest.substring(0, second);
            String mode = second < 0 ? "" : rest.substring(second + 1);
            // In the short form a source is a host path when it looks like one; a bare name is a
            // named volume.
            boolean bind = source.startsWith("/") || source.startsWith(".") || source.startsWith("~")
                    || startsWithDrive(source);
            mounts.add(new Mount(source, target, List.of(mode.split(",")).contains("ro"), bind, false));
        }
        return mounts;
    }

    private static List<Mount> tmpfsMounts(JsonNode tmpfs) {
        List<Mount> mounts = new ArrayList<>();
        List<JsonNode> entries = tmpfs.isTextual() ? List.of(tmpfs) : new ArrayList<>();
        if (tmpfs.isArray()) tmpfs.forEach(entries::add);
        for (JsonNode entry : entries) {
            String text = entry.asText("");
            int colon = text.indexOf(':');
            String target = colon < 0 ? text : text.substring(0, colon);
            String options = colon < 0 ? "" : text.substring(colon + 1);
            mounts.add(new Mount("", target, List.of(options.split(",")).contains("ro"), false, true));
        }
        return mounts;
    }

    private static boolean startsWithDrive(String text) {
        return text.length() > 2 && Character.isLetter(text.charAt(0)) && text.charAt(1) == ':'
                && (text.charAt(2) == '\\' || text.charAt(2) == '/');
    }

    /** A service's {@code environment}, from either the mapping or the {@code KEY=value} list form. */
    static Map<String, String> environment(JsonNode environment) {
        Map<String, String> values = new LinkedHashMap<>();
        if (environment.isObject()) {
            for (Map.Entry<String, JsonNode> entry : environment.properties()) {
                values.put(entry.getKey(), entry.getValue().isNull() ? null : entry.getValue().asText(""));
            }
        } else {
            for (JsonNode entry : environment) {
                String text = entry.asText("");
                int equals = text.indexOf('=');
                if (equals > 0) values.put(text.substring(0, equals), text.substring(equals + 1));
                else if (!text.isBlank()) values.put(text, null);
            }
        }
        return values;
    }

    private static String stripTrailingSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    // Best effort: only a bind source that already exists on this machine can be looked at. A
    // named volume, a ${VARIABLE}, a home-relative path Compose expands itself, or a path that
    // is not there yet says nothing.
    private static String fileWhereADirectoryIsNeeded(Mount mount, String dataPath, Path baseDir) {
        if (!mount.bind() || mount.source().isBlank() || mount.source().contains("${") || mount.source().startsWith("~")) {
            return null;
        }
        try {
            Path path = baseDir.resolve(mount.source()).normalize();
            if (Files.isRegularFile(path)) return path.toString();
            String target = normalizedContainerPath(mount.target());
            String suffix = dataPath.substring(target.equals("/") ? 1 : target.length());
            for (String component : suffix.split("/")) {
                if (component.isEmpty()) continue;
                path = path.resolve(component);
                if (Files.isRegularFile(path)) return path.toString();
            }
            return null;
        } catch (InvalidPathException e) {
            return null;
        }
    }
}

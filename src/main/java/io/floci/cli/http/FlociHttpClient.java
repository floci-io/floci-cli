package io.floci.cli.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.cli.ProductProfile;

import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class FlociHttpClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Default control-plane path prefix: every emulator serves its contract under it. */
    public static final String DEFAULT_CONTROL_PREFIX = ProductProfile.CONTROL_PREFIX;

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final Set<String> CLOUDS = Set.of("aws", "az", "gcp", "oci");

    /**
     * Paths whose pre-contract location differs on a cloud whose health cannot tell the images
     * apart: floci-az before 0.18.0 answers {@code /_floci/health} but resets on
     * {@code /_admin/reset} (204). Tried only after the contract path answered 404.
     */
    private static final Map<String, String> LEGACY_RESET_PATHS = Map.of("az", "/_admin/reset");

    private final String endpoint;
    private final String query;
    private final String controlPrefix;
    private final String commandPrefix;
    private final ProductProfile product;   // null for a bare-prefix client: no detection, no cloud check
    private final HttpClient http;

    // null until an answer decides it: whether this endpoint is a pre-contract image (legacy prefix)
    private volatile Boolean legacy;
    // the same, for the az reset path alone
    private volatile Boolean legacyReset;
    private volatile boolean legacyCertificate;

    public FlociHttpClient(String endpoint) {
        this(endpoint, DEFAULT_CONTROL_PREFIX);
    }

    /**
     * A client that sends every control call to {@code controlPrefix} as given, with no fallback.
     *
     * @param controlPrefix the control-plane path prefix exposed by the target server
     */
    public FlociHttpClient(String endpoint, String controlPrefix) {
        this(endpoint, controlPrefix, "floci", null);
    }

    /**
     * A client for {@code product}'s emulator: the {@code /_floci} contract, falling back to the
     * product's legacy prefix when the endpoint runs an older image, and hints that name its tree.
     */
    public FlociHttpClient(String endpoint, ProductProfile product) {
        this(endpoint, product.controlPrefix(), product.commandPrefix(), product);
    }

    /** Injects an HTTP transport while retaining the explicit control-prefix behavior. */
    public FlociHttpClient(String endpoint, String controlPrefix, HttpClient http) {
        this(endpoint, controlPrefix, "floci", null, http);
    }

    private FlociHttpClient(String endpoint, String controlPrefix, String commandPrefix, ProductProfile product) {
        // HTTP/1.1: the emulators speak it, and the default (HTTP/2) first tries an h2c upgrade on
        // every plain-http request. Redirects are not followed; see checkStatus.
        this(endpoint, controlPrefix, commandPrefix, product, HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build());
    }

    private FlociHttpClient(String endpoint, String controlPrefix, String commandPrefix, ProductProfile product, HttpClient http) {
        this.commandPrefix = commandPrefix;
        this.product = product;
        // Request paths go before an endpoint's query: http://h:1/?x=1 + /health is http://h:1/health?x=1.
        // A fragment is never sent, so it is dropped.
        int fragment = endpoint.indexOf('#');
        String base = fragment >= 0 ? endpoint.substring(0, fragment) : endpoint;
        int query = base.indexOf('?');
        this.query = query >= 0 ? base.substring(query) : "";
        base = query >= 0 ? base.substring(0, query) : base;
        this.endpoint = base.replaceAll("/+$", "");
        this.controlPrefix = trimSlash(controlPrefix);
        this.http = http;
    }

    private static String trimSlash(String prefix) {
        return prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    }

    /**
     * Whether this endpoint turned out to run an image older than the {@code /_floci} contract, so
     * some control call went to a legacy path. {@code doctor} turns this into an upgrade warning.
     */
    public boolean usedLegacyFallback() {
        return Boolean.TRUE.equals(legacy) || Boolean.TRUE.equals(legacyReset) || legacyCertificate;
    }

    // ---- contract detection -----------------------------------------------------------------

    private String legacyPrefix() {
        return product == null || product.legacyControlPrefix() == null
                ? null : trimSlash(product.legacyControlPrefix());
    }

    /** Whether a 404 on the contract health path tells an older image apart (gcp, oci). */
    private boolean healthDecides() {
        return legacyPrefix() != null;
    }

    /** The prefix control calls go to, probing {@code /_floci/health} once first if that decides. */
    private String prefix() throws FlociException {
        if (healthDecides() && legacy == null) {
            long deadline = deadlineIn(PROBE_TIMEOUT);
            classify(get(controlPrefix + "/health", PROBE_TIMEOUT), deadline, PROBE_TIMEOUT);
        }
        return Boolean.TRUE.equals(legacy) ? legacyPrefix() : controlPrefix;
    }

    /**
     * Decides the image from an answer of the contract health path and records it. A 404 is a
     * pre-contract image (an old floci-gcp routes the path into GCS; its 404 body is not read). A
     * 503 without the contract's {@code "status": "UP"|"DOWN"} is not a contract DOWN either (old
     * floci-gcp with GCS off answers a Google 503), so the legacy health path decides: non-404
     * there means legacy. Anything else (200, 503 DOWN, 401) is the contract. The legacy request,
     * if any, shares {@code deadline} with the contract one; its answer is returned so a health
     * call need not ask again, otherwise {@code null}.
     */
    private HttpResponse<String> classify(HttpResponse<String> contractHealth, long deadline, Duration total)
            throws FlociException {
        int status = contractHealth.statusCode();
        if (status == 404) {
            legacy = true;
        } else if (status == 503 && !hasContractStatus(contractHealth.body())) {
            String path = legacyPrefix() + "/health";
            HttpResponse<String> legacyHealth = get(path, remaining(deadline, path, total), total);
            if (legacyHealth.statusCode() != 404) {
                legacy = true;
                return legacyHealth;
            }
            // Neither path decides yet: ask again on the next call.
        } else {
            checkCloud(contractHealth.body());
            legacy = false;
        }
        return null;
    }

    private static long deadlineIn(Duration timeout) {
        return System.nanoTime() + timeout.toNanos();
    }

    /** The time left before {@code deadline} for a request to {@code path}; none left is a timeout. */
    private Duration remaining(long deadline, String path, Duration total) throws FlociException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw timedOut(path, total);
        return Duration.ofNanos(left);
    }

    private static boolean hasContractStatus(String body) {
        JsonNode status = lenientJson(body).path("status");
        return status.isTextual() && (status.asText().equals("UP") || status.asText().equals("DOWN"));
    }

    private static JsonNode lenientJson(String body) {
        try {
            JsonNode node = body == null || body.isBlank() ? null : MAPPER.readTree(body);
            return node == null ? MAPPER.missingNode() : node;
        } catch (Exception e) {
            return MAPPER.missingNode();
        }
    }

    /** Fails when a health answer names another emulator than the one this client is for. */
    private void checkCloud(String healthBody) throws FlociException {
        if (product == null) return;
        String cloud = lenientJson(healthBody).path("cloud").asText("");
        if (!CLOUDS.contains(cloud) || cloud.equals(product.name())) return;
        String port = portOf(endpoint);
        throw new WrongEmulatorException((port != null ? "port " + port : endpoint) + " answered as "
                + ProductProfile.emulatorName(cloud) + ", expected " + product.emulatorName() + " (" + product.name() + ").\n"
                + "Use 'floci " + cloud + "' commands for that emulator, or point --endpoint at the "
                + product.emulatorName() + " one.");
    }

    private static String portOf(String url) {
        try {
            int port = URI.create(url).getPort();
            return port > 0 ? String.valueOf(port) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---- control calls ----------------------------------------------------------------------

    public HealthInfo health() throws FlociException {
        return health(Duration.ofSeconds(10));
    }

    /**
     * {@link #health()} bounded by {@code timeout}, for probes that must answer quickly. The
     * timeout covers the whole call: the contract request and any legacy fallback share it.
     */
    public HealthInfo health(Duration timeout) throws FlociException {
        long deadline = deadlineIn(timeout);
        String path = controlPrefix + "/health";
        HttpResponse<String> resp;
        if (healthDecides() && legacy == null) {
            // The health call is the probe: no extra request on a contract image.
            resp = get(path, timeout);
            HttpResponse<String> legacyHealth = classify(resp, deadline, timeout);
            if (Boolean.TRUE.equals(legacy)) {
                path = legacyPrefix() + "/health";
                resp = legacyHealth != null ? legacyHealth : get(path, remaining(deadline, path, timeout), timeout);
            }
        } else {
            path = prefix() + "/health";
            resp = get(path, timeout);
        }
        // Another emulator answering is decided before its own health: it never becomes this one.
        checkCloud(resp.body());
        // Only a DOWN is reported as one; a 503 that says UP keeps a plain 503's message and status.
        if (resp.statusCode() == 503) {
            String status = lenientJson(resp.body()).path("status").asText();
            if ("DOWN".equals(status)) throw down(resp.body(), path);
            if ("UP".equals(status)) throw new EmulatorUnavailableException("Server returned HTTP 503 for " + path);
        }
        checkStatus(resp, path);
        JsonNode node = readJson(resp, path);
        return new HealthInfo(
                node.path("version").asText("unknown"),
                node.path("original_edition").asText(node.path("edition").asText("community")),
                serviceNames(node.path("services")));
    }

    /** A 503 with the contract's {@code "status": "DOWN"}: the emulator answered and reports itself unhealthy. */
    private EmulatorDownException down(String body, String path) {
        List<String> problems = new ArrayList<>();
        JsonNode list = lenientJson(body).path("problems");
        if (list.isArray()) list.forEach(p -> problems.add(p.isTextual() ? p.asText() : p.toString()));
        else list.properties().forEach(p -> problems.add(p.getKey() + ": " + (p.getValue().isTextual() ? p.getValue().asText() : p.getValue())));
        String name = product != null ? product.displayName() : "Floci";
        return new EmulatorDownException(name + " at " + endpoint + " reports itself DOWN"
                + (problems.isEmpty() ? "" : ": " + String.join("; ", problems)) + ".");
    }

    // Older images report services as an array of names; the contract reports a
    // {name: status} object, where "available" marks a disabled service. Accept both.
    private static String[] serviceNames(JsonNode services) {
        if (services.isArray()) {
            return MAPPER.convertValue(services, String[].class);
        }
        if (services.isObject()) {
            List<String> names = new ArrayList<>();
            for (Entry<String, JsonNode> service : services.properties()) {
                if (!service.getValue().asText().equals("available")) names.add(service.getKey());
            }
            return names.toArray(String[]::new);
        }
        return new String[0];
    }

    public Optional<HealthInfo> healthOptional() {
        try {
            return Optional.of(health());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public ServerInfo info() throws FlociException {
        JsonNode node = getJson(prefix() + "/info");
        return new ServerInfo(
                node.path("version").asText("unknown"),
                node.path("original_edition").asText(node.path("edition").asText("community")));
    }

    public InitState initState() throws FlociException {
        JsonNode node = getJson(prefix() + "/init");
        JsonNode completed = node.path("completed");
        return new InitState(
                completed.path("boot").asBoolean(),
                completed.path("start").asBoolean(),
                completed.path("ready").asBoolean(),
                completed.path("shutdown").asBoolean());
    }

    public boolean isReachable() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(url(prefix() + "/health"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The PEM CA certificate the server's HTTPS listener chains to. The CLI asks floci-az for it,
     * which serves it only with TLS enabled; a 404 becomes {@link TlsUnavailableException}.
     */
    public String tlsCert() throws FlociException {
        String path = legacyCertificate ? controlPrefix + "/ca.pem" : prefix() + "/tls-cert";
        Duration total = Duration.ofSeconds(10);
        long deadline = deadlineIn(total);
        try {
            HttpResponse<String> resp = certificateResponse(path, total, total);
            // Before the shared contract, AWS exposed only ca.pem. An explicit TLS-off
            // answer already speaks the contract and must not trigger this compatibility request.
            if (resp.statusCode() == 404 && product != null && "aws".equals(product.name())
                    && !legacyCertificate && !lenientJson(resp.body()).has("tlsEnabled")) {
                String fallback = controlPrefix + "/ca.pem";
                HttpResponse<String> certificate = certificateResponse(fallback, remaining(deadline, fallback, total), total);
                if (certificate.statusCode() != 404) {
                    path = fallback;
                    resp = certificate;
                    legacyCertificate = true;
                }
            }
            if (resp.statusCode() == 404) {
                String message = "";
                try {
                    message = MAPPER.readTree(resp.body()).path("message").asText("");
                } catch (Exception ignored) {
                    // Not JSON: an older server without the endpoint at all.
                }
                throw new TlsUnavailableException(
                        message.isEmpty() ? "TLS certificate not available at " + path : message,
                        message.contains("not available yet"));
            }
            if (resp.statusCode() >= 400) {
                throw new FlociException("Server returned HTTP " + resp.statusCode() + " for " + path, resp.statusCode());
            }
            return resp.body();
        } catch (FlociException e) {
            throw e;
        } catch (ConnectException e) {
            throw new FlociException("Connection refused at " + endpoint + ". Is Floci running? Try '" + commandPrefix + " status' or '" + commandPrefix + " start'.");
        } catch (Exception e) {
            throw new FlociException("Request failed: " + e.getMessage());
        }
    }

    /** Certificate endpoints serve PEM, so the JSON request helper's Accept header is inappropriate. */
    private HttpResponse<String> certificateResponse(String path, Duration timeout, Duration total) throws Exception {
        HttpRequest request = HttpRequest.newBuilder().uri(url(path)).timeout(timeout).GET().build();
        return exchange(request, HttpResponse.BodyHandlers.ofString(), path, timeout, total);
    }

    /**
     * Deletes every resource the emulator holds ({@code POST /_floci/state/reset}). Any 2xx is
     * success: the contract answers 200, the az legacy path 204 with no body. floci-az before
     * 0.18.0 has no contract reset, so on az a 404 there is retried once on
     * {@code /_admin/reset}, which is kept for the rest of the run only if it answers non-404.
     */
    public Map<String, Object> resetState() throws FlociException {
        String contract = prefix() + "/state/reset";
        String legacyPath = product == null ? null : LEGACY_RESET_PATHS.get(product.name());
        if (legacyPath == null || Boolean.FALSE.equals(legacyReset)) return postJson(contract, "{}");
        if (Boolean.TRUE.equals(legacyReset)) return postJson(legacyPath, "{}");
        Map<String, Object> answer;
        try {
            answer = postJson(contract, "{}");
        } catch (FlociException e) {
            if (e.status() != 404) throw e;
            try {
                answer = postJson(legacyPath, "{}");
            } catch (FlociException legacyFailure) {
                // Neither path knows it: report the contract answer and decide nothing.
                if (legacyFailure.status() == 404) throw e;
                legacyReset = true;
                throw legacyFailure;
            }
            legacyReset = true;
            return answer;
        }
        legacyReset = false;
        return answer;
    }

    public Map<String, Object> postSnapshot(String name) throws FlociException {
        return postJson(prefix() + "/snapshots/" + snapshotSegment(name), "{}");
    }

    public Map<String, Object> loadSnapshot(String name) throws FlociException {
        return postJson(prefix() + "/snapshots/" + snapshotSegment(name) + "/load", "{}");
    }

    public JsonNode listSnapshots() throws FlociException {
        return getJson(prefix() + "/snapshots");
    }

    public void deleteSnapshot(String name) throws FlociException {
        deleteRequest(prefix() + "/snapshots/" + snapshotSegment(name));
    }

    private JsonNode getJson(String path) throws FlociException {
        return getJson(path, Duration.ofSeconds(10));
    }

    private JsonNode getJson(String path, Duration timeout) throws FlociException {
        HttpResponse<String> resp = get(path, timeout);
        checkStatus(resp, path);
        return readJson(resp, path);
    }

    /** One GET, whatever its status; transport failures become a {@link FlociException}. */
    private HttpResponse<String> get(String path, Duration timeout) throws FlociException {
        return get(path, timeout, timeout);
    }

    /** {@link #get(String, Duration)} where a timeout is reported as {@code reported}, the whole call's budget. */
    private HttpResponse<String> get(String path, Duration timeout, Duration reported) throws FlociException {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(url(path))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            return exchange(req, HttpResponse.BodyHandlers.ofString(), path, timeout, reported);
        } catch (FlociException e) {
            throw e;
        } catch (Exception e) {
            throw requestFailed(e);
        }
    }

    /** Bounds the entire response, including a body that stalls after the headers arrive. */
    private <T> HttpResponse<T> exchange(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                        String path, Duration timeout, Duration reported) throws FlociException {
        CompletableFuture<HttpResponse<T>> pending = http.sendAsync(request, handler);
        try {
            return pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw timedOut(path, reported);
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new FlociException("Request interrupted.\nRe-run the command.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ConnectException) {
                throw new FlociException("Connection refused at " + endpoint + ". Is Floci running? Try '"
                        + commandPrefix + " status' or '" + commandPrefix + " start'.");
            }
            // The request's own timeout (before headers) may fire just before the deadline above.
            if (cause instanceof HttpTimeoutException) throw timedOut(path, reported);
            throw requestFailed(cause);
        }
    }

    private FlociException requestFailed(Throwable cause) {
        String detail = cause.getMessage();
        if (detail == null || detail.isBlank()) detail = cause.getClass().getSimpleName();
        return new FlociException("Request failed: " + detail + "\nCheck the endpoint " + endpoint
                + " or run '" + commandPrefix + " status'.");
    }

    private FlociException timedOut(String path, Duration timeout) {
        return new FlociException("No complete response from " + endpoint + path + " within "
                + timeout.toMillis() + " ms. Is Floci running? Try '" + commandPrefix + " status'.");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postJson(String path, String body) throws FlociException {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(url(path))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = exchange(req, HttpResponse.BodyHandlers.ofString(), path,
                    Duration.ofSeconds(30), Duration.ofSeconds(30));
            checkStatus(resp, path);
            if (resp.body() == null || resp.body().isBlank()) return Map.of();
            return MAPPER.convertValue(readJson(resp, path), Map.class);
        } catch (FlociException e) {
            throw e;
        } catch (Exception e) {
            throw requestFailed(e);
        }
    }

    private void deleteRequest(String path) throws FlociException {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(url(path))
                    .timeout(Duration.ofSeconds(10))
                    .DELETE()
                    .build();
            HttpResponse<Void> resp = exchange(req, HttpResponse.BodyHandlers.discarding(), path,
                    Duration.ofSeconds(10), Duration.ofSeconds(10));
            checkStatus(resp, path);
        } catch (FlociException e) {
            throw e;
        } catch (Exception e) {
            throw requestFailed(e);
        }
    }

    public record HealthInfo(String version, String edition, String[] services) {}
    public record ServerInfo(String version, String edition) {}
    public record InitState(boolean boot, boolean start, boolean ready, boolean shutdown) {}

    private URI url(String path) {
        return URI.create(endpoint + path + query);
    }

    // A redirect usually means --endpoint names a proxy or the wrong address; following it
    // silently could send requests elsewhere, so it is reported instead.
    private void checkStatus(HttpResponse<?> resp, String path) throws FlociException {
        int status = resp.statusCode();
        if (status >= 300 && status < 400) {
            String location = resp.headers().firstValue("Location").orElse("another address");
            throw new FlociException("Server redirected " + path + " to " + location + ".\n"
                    + "Point --endpoint at the address Floci listens on.", status);
        }
        if (status >= 400) {
            throw new FlociException("Server returned HTTP " + status + " for " + path, status);
        }
    }

    private JsonNode readJson(HttpResponse<String> resp, String path) throws FlociException {
        try {
            return MAPPER.readTree(resp.body());
        } catch (Exception e) {
            throw new FlociException("The response from " + endpoint + path + " is not JSON, so this may not be a Floci server.\n"
                    + "Run '" + commandPrefix + " status' to see the endpoint the emulator answers on.", resp.statusCode());
        }
    }

    /**
     * Why {@code name} cannot be a snapshot name, or {@code null}. Commands ask before they send
     * anything, so a bad name is a usage error rather than a failed request.
     */
    public static String snapshotNameError(String name) {
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..") || name.contains("/")) {
            return "Invalid snapshot name '" + name + "'.\n"
                    + "Use a name that is not '.' or '..' and has no '/'.";
        }
        return null;
    }

    /** A snapshot name as one URL path segment; names that could change the path are refused. */
    static String snapshotSegment(String name) throws FlociException {
        String invalid = snapshotNameError(name);
        if (invalid != null) throw new FlociException(invalid);
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

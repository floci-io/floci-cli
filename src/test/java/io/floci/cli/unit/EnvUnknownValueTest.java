package io.floci.cli.unit;

import io.floci.cli.FlociCli;
import io.floci.cli.config.ProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** gcp and az env refuse a --service or --format they do not know, instead of ignoring it. */
class EnvUnknownValueTest {

    @TempDir
    Path tempDir;

    private String stdout;
    private String stderr;

    private int run(String commandLine) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf));
        System.setErr(new PrintStream(errBuf));
        try {
            return FlociCli.buildCommandLine(new ProfileStore(tempDir)).execute((commandLine
                    + " --endpoint http://localhost:1 --container floci-env-test-none").split(" "));
        } finally {
            System.setOut(out);
            System.setErr(err);
            stdout = outBuf.toString();
            stderr = errBuf.toString();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "gcp env --service pubusb | Unknown service 'pubusb'",
            "gcp env --service gcs,\tPubUsb | Unknown service 'PubUsb'",
            "gcp env --service firebase | iam or firebaseauth.",
            "az env --service blob,\tBlobb | Unknown service 'Blobb'",
            "az env --format sdkvars | Unknown format 'sdkvars'",
            "az env --format Sdk_Vars | Unknown format 'Sdk_Vars'",
            "az env --format SDKVARS --service blob | Unknown format 'SDKVARS'"})
    void anUnknownValueExitsTwo(String commandLine, String error) {
        assertEquals(2, run(commandLine));
        assertTrue(stderr.contains(error), stderr);
        assertEquals("", stdout);
    }

    /** A known name or format is read in any case; names are trimmed and an empty entry is skipped. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "gcp env --service gcs,pubsub | gcp env --service GCS,,\tPubSub",
            "az env --service blob,queue | az env --service BLOB,,\tQueue",
            "az env | az env --format connection-string",
            "az env | az env --format CONNECTION-STRING",
            "az env --format sdk-vars | az env --format SDK-VARS",
            "az env --service blob | az env --format Sdk-Vars --service blob"})
    void aKnownValueIsReadInAnyCase(String canonical, String variant) {
        assertEquals(0, run(canonical), stderr);
        String expected = stdout;
        assertEquals(0, run(variant), stderr);
        assertEquals(expected, stdout);
    }

    /** floci-gcp serves Firebase Auth; the Firebase Admin SDKs read the variable as host:port, without a scheme. */
    @Test
    void firebaseAuthIsAKnownService() {
        assertEquals(0, run("gcp env --service gcs,firebaseauth"), stderr);
        assertTrue(stdout.contains("export STORAGE_EMULATOR_HOST='http://localhost:1'"), stdout);
        assertTrue(stdout.contains("export FIREBASE_AUTH_EMULATOR_HOST='localhost:1'"), stdout);
    }

    /** Like iam, firebaseauth is printed only when --service names it. */
    @Test
    void firebaseAuthIsOptIn() {
        assertEquals(0, run("gcp env"), stderr);
        assertFalse(stdout.contains("FIREBASE_AUTH"), stdout);
    }

    /** Service names are plain ASCII words: a Turkish default locale lowercases "IAM" with a dotless i. */
    @Test
    void serviceNamesDoNotDependOnTheDefaultLocale() {
        Locale before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            assertEquals(0, run("gcp env --service FIRESTORE,IAM"), stderr);
            assertTrue(stdout.contains("FIRESTORE_EMULATOR_HOST") && stdout.contains("IAM_EMULATOR_HOST"), stdout);
            assertEquals(0, run("az env --service FUNCTIONS,APP-CONFIG"), stderr);
            assertTrue(stdout.contains("AZURE_FUNCTIONS_ENDPOINT") && stdout.contains("AZURE_APP_CONFIGURATION_ENDPOINT"), stdout);
        } finally {
            Locale.setDefault(before);
        }
    }
}

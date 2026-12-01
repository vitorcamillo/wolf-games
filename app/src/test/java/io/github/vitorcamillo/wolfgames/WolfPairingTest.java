package io.github.vitorcamillo.wolfgames;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.util.Comparator;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** JVM tests for the pairing crypto, the JSON contracts and the generated config. */
public class WolfPairingTest {
    private static final String HOST = "11111111-2222-4333-8444-555555555555";
    private static final char[] PASSWORD = "pairing-test-only".toCharArray();
    static Path directory, keystore;
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @BeforeClass public static void createCertificate() throws Exception {
        directory = Files.createTempDirectory("wolf-pairing-test-");
        keystore = directory.resolve("pairing.p12");
        Process process = new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool",
                "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Wolf Pairing", "-ext", "SAN=ip:127.0.0.1",
                "-validity", "1", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass", new String(PASSWORD), "-noprompt")
                .redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertEquals(new String(output, StandardCharsets.UTF_8), 0, process.waitFor());
    }

    @AfterClass public static void deleteCertificate() throws Exception {
        if (directory != null) try (java.util.stream.Stream<Path> files = Files.walk(directory)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    @Test public void proofMatchesIndependentVector() throws Exception {
        String pin = "123456";
        String fp = "ab".repeat(32);
        String nonce = "cd".repeat(16);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pin.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        byte[] raw = mac.doFinal((fp + "|" + nonce).getBytes(StandardCharsets.US_ASCII));
        StringBuilder expected = new StringBuilder();
        for (byte b : raw) expected.append(String.format("%02x", b));
        assertEquals(expected.toString(), WolfPairing.computeProof(pin, fp, nonce));
    }

    @Test public void pinAlwaysSixDigits() throws Exception {
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 200; i++) assertTrue(WolfPairing.generatePin(random).matches("[0-9]{6}"));
        assertTrue(WolfPairing.generatePin().matches("[0-9]{6}"));
    }

    @Test public void nonceIs32LowerHex() throws Exception {
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 50; i++) assertTrue(WolfPairing.generateNonce(random).matches("[0-9a-f]{32}"));
        assertTrue(WolfPairing.generateNonce().matches("[0-9a-f]{32}"));
    }

    @Test public void requestRoundTrip() throws Exception {
        JSONObject request = WolfPairing.buildPairRequest("TV", "cd".repeat(16), "ab".repeat(32));
        assertEquals("TV", request.getString("device_name"));
        assertEquals("cd".repeat(16), request.getString("nonce"));
        assertEquals("ab".repeat(32), request.getString("proof"));
        assertEquals("TV", WolfPairing.sanitizeDeviceName("TV"));
        assertTrue(WolfPairing.sanitizeDeviceName("  TV\n Modelo \u0000 ").startsWith("TV"));
        assertEquals(40, WolfPairing.sanitizeDeviceName("x".repeat(100)).length());
        assertEquals("Android", WolfPairing.sanitizeDeviceName("\n\u0000"));
        String id = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        assertEquals(id, WolfPairing.parsePairRequest(new JSONObject().put("request_id", id).put("expires_in", 120).toString()));
    }

    @Test public void invalidPairResponsesRejected() throws Exception {
        for (String bad : new String[]{"broken", "{}", "{\"request_id\":\"not-a-uuid\",\"expires_in\":120}",
                "{\"request_id\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
                "{\"request_id\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"expires_in\":0}"}) {
            assertThrows(bad, IllegalArgumentException.class, () -> WolfPairing.parsePairRequest(bad));
        }
        assertNull(WolfPairing.parseStatus(new JSONObject().put("status", "pending").toString()));
        String token = "t".repeat(32);
        JSONObject approved = new JSONObject().put("status", "approved").put("token", token).put("host_uuid", HOST);
        WolfPairing.Approved parsed = WolfPairing.parseStatus(approved.toString());
        assertEquals(HOST, parsed.hostUuid);
        assertEquals(token, parsed.token);
        for (String bad : new String[]{"broken", "{\"status\":\"weird\"}",
                new JSONObject().put("status", "approved").put("host_uuid", HOST).toString(),
                new JSONObject().put("status", "approved").put("token", token).toString(),
                new JSONObject().put("status", "approved").put("token", "short").put("host_uuid", HOST).toString(),
                new JSONObject().put("status", "approved").put("token", token).put("host_uuid", "bad").toString()}) {
            assertThrows(bad, IllegalArgumentException.class, () -> WolfPairing.parseStatus(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.computeProof("123", "ab".repeat(32), "cd".repeat(16)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildPairRequest("TV", "xyz", "ab".repeat(32)));
    }

    @Test public void generatedConfigLoads() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (java.io.InputStream input = Files.newInputStream(keystore)) {
            store.load(input, PASSWORD);
        }
        Certificate certificate = store.getCertificate("fixture");
        byte[] der = certificate.getEncoded();
        assertTrue(WolfPairing.sha256Hex(der).matches("[0-9a-f]{64}"));
        String token = "tok-" + "x".repeat(32);
        JSONObject config = WolfPairing.buildConfig(HOST, token, der);
        File target = new File(folder.getRoot(), "wolf-control.json");
        WolfPairing.writeConfig(target, config);
        assertNotNull(WolfControlClient.load(target));
        JSONObject stored = new JSONObject(new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
        assertEquals(1, stored.getInt("version"));
        assertEquals(HOST, stored.getString("host_uuid"));
        assertEquals(token, stored.getString("token"));
    }

    @Test public void cancelledAttemptDoesNotBlockRestartWithDelayedApproval() throws Exception {
        String requestId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        String token = "t".repeat(32);
        String pending = new JSONObject().put("status", "pending").toString();
        String approved = new JSONObject().put("status", "approved").put("token", token).put("host_uuid", HOST).toString();
        java.util.concurrent.atomic.AtomicBoolean firstCancelled = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean secondCancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        WolfPairing.StatusFetcher delayed = id -> calls.incrementAndGet() == 1
                ? new WolfPairing.HttpResult(200, pending) : new WolfPairing.HttpResult(200, approved);
        WolfPairing.Sleeper noSleep = ms -> {};
        assertThrows(java.io.InterruptedIOException.class,
                () -> WolfPairing.awaitApproval(delayed, requestId, 5000, noSleep, firstCancelled::get));
        WolfPairing.Approved result = WolfPairing.awaitApproval(delayed, requestId, 5000, noSleep, secondCancelled::get);
        assertEquals(HOST, result.hostUuid);
        assertEquals(token, result.token);
        // O fetcher atrasado só foi consumido pela segunda tentativa; cancelar a primeira não cancela a segunda.
        assertEquals(2, calls.get());
        assertFalse(secondCancelled.get());
    }
}

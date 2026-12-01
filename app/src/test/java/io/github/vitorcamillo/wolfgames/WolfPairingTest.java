package io.github.vitorcamillo.wolfgames;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** JVM tests for the SPAKE2 pairing crypto, the JSON contracts and the generated config. */
public class WolfPairingTest {
    private static final String HOST = "11111111-2222-4333-8444-555555555555";
    private static final char[] PASSWORD = "pairing-test-only".toCharArray();
    static Path directory, keystore;
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    // Vetor gerado pelo servidor real: pin "123456", fingerprint "ab" x32, nonce "0f" x16,
    // requestId 3f2b1c4d-..., x do cliente 0x1234567890abcdef, y do servidor 0xfedcba0987654321.
    private static final String PIN = "123456";
    private static final String FP = "ab".repeat(32);
    private static final String NONCE = "0f".repeat(16);
    private static final String REQUEST_ID = "3f2b1c4d-5e6f-4a1b-8c2d-9e0f1a2b3c4d";
    private static final BigInteger X_EPH = new BigInteger("1234567890abcdef", 16);
    private static final BigInteger Y_EPH = new BigInteger("fedcba0987654321", 16);
    private static final String X_HEX = "affce87a2c6a5fe18a27206a5d361413133ecdfc6f4075855fdcbc873afe3bed10c74b9718ab868b8d0605dc0be32c4088c3fe8d99d3cfd459cbfcc7536befda4937398ef573d2371bb855e06dcfbbabf4d7a190aecbbc466d112725a26172b0b87f63e674ea6e3a00cf63cd9df8f29973b0df07c1ad3d419d7ae99f98511ccbf3ec1a1be51551b731276ff2444eed8d2b045ceebd6c1c38ed7b79ae4f7b81004a72c16bd5c66576ee3cd7fbb6dfdb9597aecd2df311f696e5500056cbb2b4c8d92c7a7c00e514a31637d65d5ab932b7852fc9dd6ef19ec0884a2664af74c23cd41d0a8b94dd8685d84ab81a354259d673fb0683a4397aa653722d23a6c525b7";
    private static final String Y_HEX = "d95e6ce1caae6d88549652bde1d24cf30cd8ad6ab951b11e75579aa91f720f2b806d9de8704abc85a5e8ce04ec22a8031e3bad72a7584a936724dad2642d0584ab3ebae2c317424e961d1bbf832c897562f488f77902eaae1139477200be9f4e26a3e9680a61a7a6e0f8c81a190d742bdf9e7b87d13a1ec421ccceb20cb5da72fe8976ff8d99542fbedee0c41f709dee20c1b0df795f86dfe2ceaf546122e010522d8aefb6360731ca3958b21e3f1f3a7d1fe1716ffa78a32711e7a287213df9ed140e935d38b27197e2fc710df73717c3eff875d4f168f7f8fcf0c21ec0b45fd7d0b01b46fd6bf4d3df4e8da27cd4805eed0b2cc6f8fd6348ac7e86f3c8ff76";
    private static final String CLIENT_CONF = "61d330847ee1ed16b400eefe36b3999291d7b24b8ba3152fc548719290558544";
    private static final String SERVER_CONF = "7efc7547e185d7b0628cc814487a615f2a7184201a62e0c1c74b90170bc12640";

    /** Servidor SPAKE2 fake com y fixo, reimplementado a partir da spec (independente de WolfPairing). */
    static final class FakeServer {
        final String pin, fp, nonce, requestId;
        final BigInteger y;
        FakeServer(String pin, String fp, String nonce, String requestId, BigInteger y) {
            this.pin = pin; this.fp = fp; this.nonce = nonce; this.requestId = requestId; this.y = y;
        }
        BigInteger scalar() throws Exception {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("wolf-control-pake-v1|password|" + fp + "|" + pin).getBytes(StandardCharsets.US_ASCII));
            BigInteger w = new BigInteger(1, digest).mod(WolfPairing.SPAKE2_Q);
            return w.equals(BigInteger.ZERO) ? BigInteger.ONE : w;
        }
        BigInteger shareY() throws Exception {
            return WolfPairing.SPAKE2_G.modPow(y, WolfPairing.SPAKE2_P)
                    .multiply(WolfPairing.SPAKE2_N.modPow(scalar(), WolfPairing.SPAKE2_P)).mod(WolfPairing.SPAKE2_P);
        }
        String shareHex() throws Exception {
            return pad512(shareY());
        }
        byte[] keyFor(String xHex) throws Exception {
            BigInteger x = new BigInteger(xHex, 16);
            BigInteger w = scalar();
            BigInteger k = x.multiply(WolfPairing.SPAKE2_M.modPow(w, WolfPairing.SPAKE2_P).modInverse(WolfPairing.SPAKE2_P))
                    .mod(WolfPairing.SPAKE2_P).modPow(y, WolfPairing.SPAKE2_P);
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            msg.write("wolf-control-pake-v1".getBytes(StandardCharsets.US_ASCII));
            msg.write('|');
            msg.write(fp.getBytes(StandardCharsets.US_ASCII));
            msg.write('|');
            msg.write(nonce.getBytes(StandardCharsets.US_ASCII));
            msg.write('|');
            msg.write(raw256(x));
            msg.write('|');
            msg.write(raw256(shareY()));
            msg.write('|');
            msg.write(raw256(k));
            return MessageDigest.getInstance("SHA-256").digest(msg.toByteArray());
        }
        String confirmation(String xHex, String side) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyFor(xHex), "HmacSHA256"));
            byte[] out = mac.doFinal((side + "|" + requestId + "|" + fp + "|" + nonce).getBytes(StandardCharsets.US_ASCII));
            return hex(out);
        }
    }

    private static String pad512(BigInteger value) {
        String digits = value.toString(16);
        StringBuilder out = new StringBuilder(512);
        for (int i = digits.length(); i < 512; i++) out.append('0');
        return out.append(digits).toString();
    }

    private static byte[] raw256(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[256];
        if (raw.length == 257 && raw[0] == 0) System.arraycopy(raw, 1, out, 0, 256);
        else if (raw.length <= 256) System.arraycopy(raw, 0, out, 256 - raw.length, raw.length);
        else throw new IllegalArgumentException("oversize");
        return out;
    }

    private static String hex(byte[] raw) {
        StringBuilder out = new StringBuilder(raw.length * 2);
        for (byte b : raw) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static String obj(String... kv) {
        try {
            JSONObject json = new JSONObject();
            for (int i = 0; i < kv.length; i += 2) json.put(kv[i], kv[i + 1]);
            return json.toString();
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String approvedJson(String token, String host, String serverConf) {
        return obj("status", "approved", "token", token, "host_uuid", host, "server_confirmation", serverConf);
    }

    private static String pendingJson() {
        return obj("status", "pending");
    }

    private static String confirmJson(String serverShare) {
        return obj("status", "confirm", "server_share", serverShare);
    }

    private static WolfPairing.Spake2Client vectorClient() {
        return new WolfPairing.Spake2Client(PIN, FP, NONCE, X_EPH);
    }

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

    @Test public void spake2GroupConstantsMatchSpec() {
        assertTrue(WolfPairing.SPAKE2_M.toString(16).startsWith("92523417f59905d4"));
        assertTrue(WolfPairing.SPAKE2_N.toString(16).startsWith("a5cb549566e6a52c"));
    }

    @Test public void shareMatchesServerVector() {
        assertEquals(X_HEX, vectorClient().share());
    }

    @Test public void confirmationMatchesServerVector() throws Exception {
        FakeServer server = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        assertEquals(Y_HEX, server.shareHex());
        WolfPairing.Spake2Client client = vectorClient();
        assertEquals(CLIENT_CONF, client.confirmation(REQUEST_ID, Y_HEX));
        assertEquals(CLIENT_CONF, server.confirmation(X_HEX, "client"));
        assertEquals(SERVER_CONF, server.confirmation(X_HEX, "server"));
        assertTrue(client.verifyServer(REQUEST_ID, SERVER_CONF));
    }

    @Test public void verifyServerSemantics() throws Exception {
        WolfPairing.Spake2Client fresh = vectorClient();
        assertFalse(fresh.verifyServer(REQUEST_ID, SERVER_CONF));
        WolfPairing.Spake2Client client = vectorClient();
        assertEquals(CLIENT_CONF, client.confirmation(REQUEST_ID, Y_HEX));
        assertTrue(client.verifyServer(REQUEST_ID, SERVER_CONF));
        String flipped = SERVER_CONF.substring(0, 63) + (SERVER_CONF.charAt(63) == '0' ? '1' : '0');
        assertFalse(client.verifyServer(REQUEST_ID, flipped));
        assertFalse(client.verifyServer("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", SERVER_CONF));
        assertFalse(client.verifyServer(REQUEST_ID, null));
    }

    @Test public void invalidSharesRejected() {
        WolfPairing.Spake2Client client = vectorClient();
        String pMinusOne = pad512(WolfPairing.SPAKE2_P.subtract(BigInteger.ONE));
        for (String bad : new String[]{"a".repeat(511), Y_HEX.toUpperCase(), "0".repeat(511) + "1", pMinusOne}) {
            assertThrows(bad.substring(0, 16), IllegalArgumentException.class, () -> client.confirmation(REQUEST_ID, bad));
        }
        assertThrows(IllegalArgumentException.class, () -> client.confirmation("not-a-uuid", Y_HEX));
    }

    @Test public void invalidInputsRejected() {
        for (String badPin : new String[]{null, "", "12345", "1234567", "12345a", "abcdef"}) {
            assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(badPin, FP, NONCE, X_EPH));
        }
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, "gg".repeat(32), NONCE, X_EPH));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, "ab".repeat(31), NONCE, X_EPH));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, FP, "0f".repeat(15), X_EPH));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, FP, NONCE, (BigInteger) null));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, FP, NONCE, BigInteger.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, FP, NONCE, WolfPairing.SPAKE2_Q));
        assertThrows(IllegalArgumentException.class, () -> new WolfPairing.Spake2Client(PIN, FP, NONCE, (SecureRandom) null));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildPairRequest("TV", "xyz", "ab".repeat(256)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildPairRequest("TV", "0f".repeat(16), "ab".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildConfirm("not-a-uuid", NONCE, "00".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildConfirm(REQUEST_ID, "xyz", "00".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.buildConfirm(REQUEST_ID, NONCE, "00".repeat(31)));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.pairConfirmUrl(null));
        assertThrows(IllegalArgumentException.class, () -> WolfPairing.pairConfirmUrl(""));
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

    @Test public void randomEphemeralStaysInRange() {
        for (int i = 0; i < 20; i++) {
            WolfPairing.Spake2Client client = new WolfPairing.Spake2Client(PIN, FP, NONCE, new SecureRandom());
            assertTrue(client.share().matches("[0-9a-f]{512}"));
        }
    }

    @Test public void requestSendsPakeShareWithoutProof() throws Exception {
        String share = vectorClient().share();
        JSONObject request = WolfPairing.buildPairRequest("TV", "cd".repeat(16), share);
        assertEquals("TV", request.getString("device_name"));
        assertEquals("cd".repeat(16), request.getString("nonce"));
        assertEquals(share, request.getString("pake_share"));
        assertEquals(3, request.length());
        assertFalse(request.has("proof"));
        assertEquals("TV", WolfPairing.sanitizeDeviceName("TV"));
        assertTrue(WolfPairing.sanitizeDeviceName("  TV\n Modelo \u0000 ").startsWith("TV"));
        assertEquals(40, WolfPairing.sanitizeDeviceName("x".repeat(100)).length());
        assertEquals("Android", WolfPairing.sanitizeDeviceName("\n\u0000"));
        String id = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        assertEquals(id, WolfPairing.parsePairRequest(new JSONObject().put("request_id", id).put("expires_in", 120).toString()));
        assertEquals("https://1.2.3.4:47991/v1/pair/confirm", WolfPairing.pairConfirmUrl("1.2.3.4"));
        JSONObject confirm = WolfPairing.buildConfirm(id, "cd".repeat(16), "00".repeat(32));
        assertEquals(id, confirm.getString("request_id"));
        assertEquals("cd".repeat(16), confirm.getString("nonce"));
        assertEquals("00".repeat(32), confirm.getString("confirmation"));
        assertEquals(3, confirm.length());
    }

    @Test public void invalidPairResponsesRejected() throws Exception {
        for (String bad : new String[]{"broken", "{}", "{\"request_id\":\"not-a-uuid\",\"expires_in\":120}",
                "{\"request_id\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
                "{\"request_id\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"expires_in\":0}"}) {
            assertThrows(bad, IllegalArgumentException.class, () -> WolfPairing.parsePairRequest(bad));
        }
        WolfPairing.StatusResult pending = WolfPairing.parseStatus(pendingJson());
        assertEquals("pending", pending.status);
        assertNull(pending.serverShare);
        WolfPairing.StatusResult confirm = WolfPairing.parseStatus(confirmJson(Y_HEX));
        assertEquals("confirm", confirm.status);
        assertEquals(Y_HEX, confirm.serverShare);
        String token = "t".repeat(32);
        WolfPairing.StatusResult approved = WolfPairing.parseStatus(approvedJson(token, HOST, "00".repeat(32)));
        assertEquals("approved", approved.status);
        assertEquals(HOST, approved.hostUuid);
        assertEquals(token, approved.token);
        assertEquals("00".repeat(32), approved.serverConfirmation);
        for (String bad : new String[]{"broken", "{\"status\":\"weird\"}",
                new JSONObject().put("status", "confirm").toString(),
                new JSONObject().put("status", "confirm").put("server_share", "ab").toString(),
                new JSONObject().put("status", "confirm").put("server_share", Y_HEX.toUpperCase()).toString(),
                new JSONObject().put("status", "approved").put("host_uuid", HOST).put("server_confirmation", "00".repeat(32)).toString(),
                new JSONObject().put("status", "approved").put("token", token).put("server_confirmation", "00".repeat(32)).toString(),
                new JSONObject().put("status", "approved").put("token", "short").put("host_uuid", HOST).put("server_confirmation", "00".repeat(32)).toString(),
                new JSONObject().put("status", "approved").put("token", token).put("host_uuid", "bad").put("server_confirmation", "00".repeat(32)).toString(),
                new JSONObject().put("status", "approved").put("token", token).put("host_uuid", HOST).toString(),
                new JSONObject().put("status", "approved").put("token", token).put("host_uuid", HOST).put("server_confirmation", "zz".repeat(32)).toString()}) {
            assertThrows(bad, IllegalArgumentException.class, () -> WolfPairing.parseStatus(bad));
        }
    }

    @Test public void approvalFlowConfirmThenApproved() throws Exception {
        FakeServer server = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        String serverShare = server.shareHex();
        WolfPairing.Spake2Client client = vectorClient();
        String clientShare = client.share();
        String serverConf = server.confirmation(clientShare, "server");
        String token = "t".repeat(32);
        Deque<WolfPairing.HttpResult> polls = new ArrayDeque<>();
        polls.add(new WolfPairing.HttpResult(200, pendingJson()));
        polls.add(new WolfPairing.HttpResult(200, confirmJson(serverShare)));
        polls.add(new WolfPairing.HttpResult(200, approvedJson(token, HOST, serverConf)));
        java.util.List<String> sent = new java.util.ArrayList<>();
        WolfPairing.StatusFetcher fetcher = id -> polls.poll();
        String expectedClientConf = server.confirmation(clientShare, "client");
        WolfPairing.Confirmer confirmer = (id, conf) -> {
            assertEquals(REQUEST_ID, id);
            assertEquals(expectedClientConf, conf);
            sent.add(conf);
            return new WolfPairing.HttpResult(200, obj("status", "approved", "server_confirmation", serverConf));
        };
        WolfPairing.Approved approved = WolfPairing.awaitApproval(fetcher, confirmer, client, REQUEST_ID, 5000, ms -> {}, () -> false);
        assertEquals(HOST, approved.hostUuid);
        assertEquals(token, approved.token);
        assertEquals(1, sent.size());
    }

    @Test public void confirmRejectedOnceThenNewShareSucceeds() throws Exception {
        BigInteger y2 = new BigInteger("1234567890abcdef", 16);
        FakeServer first = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        FakeServer second = new FakeServer(PIN, FP, NONCE, REQUEST_ID, y2);
        String share1 = first.shareHex();
        String share2 = second.shareHex();
        WolfPairing.Spake2Client client = vectorClient();
        String clientShare = client.share();
        String token2 = "n".repeat(32);
        Deque<WolfPairing.HttpResult> polls = new ArrayDeque<>();
        polls.add(new WolfPairing.HttpResult(200, pendingJson()));
        polls.add(new WolfPairing.HttpResult(200, confirmJson(share1)));
        polls.add(new WolfPairing.HttpResult(200, pendingJson()));
        polls.add(new WolfPairing.HttpResult(200, confirmJson(share2)));
        polls.add(new WolfPairing.HttpResult(200, approvedJson(token2, HOST, second.confirmation(clientShare, "server"))));
        java.util.List<String> sent = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        WolfPairing.StatusFetcher fetcher = id -> polls.poll();
        String secondClientConf = second.confirmation(clientShare, "client");
        String secondServerConf = second.confirmation(clientShare, "server");
        WolfPairing.Confirmer confirmer = (id, conf) -> {
            sent.add(conf);
            if (calls.getAndIncrement() == 0) return new WolfPairing.HttpResult(401, "wrong pin");
            assertEquals(secondClientConf, conf);
            return new WolfPairing.HttpResult(200, obj("status", "approved", "server_confirmation", secondServerConf));
        };
        WolfPairing.Approved approved = WolfPairing.awaitApproval(fetcher, confirmer, client, REQUEST_ID, 5000, ms -> {}, () -> false);
        assertEquals(token2, approved.token);
        assertEquals(HOST, approved.hostUuid);
        assertEquals(2, sent.size());
        assertEquals(first.confirmation(clientShare, "client"), sent.get(0));
        assertEquals(second.confirmation(clientShare, "client"), sent.get(1));
    }

    @Test public void approvedWithWrongServerConfirmationFails() throws Exception {
        FakeServer server = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        WolfPairing.Spake2Client client = vectorClient();
        client.confirmation(REQUEST_ID, server.shareHex());
        String good = server.confirmation(client.share(), "server");
        String bad = good.substring(0, 63) + (good.charAt(63) == '0' ? '1' : '0');
        WolfPairing.StatusFetcher fetcher = id -> new WolfPairing.HttpResult(200, approvedJson("t".repeat(32), HOST, bad));
        WolfPairing.Confirmer never = (id, conf) -> {
            throw new AssertionError("unexpected confirm");
        };
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> WolfPairing.awaitApproval(fetcher, never, client, REQUEST_ID, 5000, ms -> {}, () -> false));
        assertEquals("protocol_error", e.getMessage());
    }

    @Test public void approvedWithoutConfirmFails() {
        WolfPairing.Spake2Client client = vectorClient();
        WolfPairing.StatusFetcher fetcher = id -> new WolfPairing.HttpResult(200, approvedJson("t".repeat(32), HOST, "00".repeat(32)));
        WolfPairing.Confirmer never = (id, conf) -> {
            throw new AssertionError("unexpected confirm");
        };
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> WolfPairing.awaitApproval(fetcher, never, client, REQUEST_ID, 5000, ms -> {}, () -> false));
        assertEquals("protocol_error", e.getMessage());
    }

    @Test public void confirmNotFoundFails() throws Exception {
        FakeServer server = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        WolfPairing.Spake2Client client = vectorClient();
        Deque<WolfPairing.HttpResult> polls = new ArrayDeque<>();
        polls.add(new WolfPairing.HttpResult(200, confirmJson(server.shareHex())));
        WolfPairing.StatusFetcher fetcher = id -> polls.poll();
        WolfPairing.Confirmer gone = (id, conf) -> new WolfPairing.HttpResult(404, "gone");
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> WolfPairing.awaitApproval(fetcher, gone, client, REQUEST_ID, 5000, ms -> {}, () -> false));
        assertEquals("not_concluded", e.getMessage());
    }

    @Test public void confirmServerErrorFailsImmediately() throws Exception {
        FakeServer server = new FakeServer(PIN, FP, NONCE, REQUEST_ID, Y_EPH);
        WolfPairing.Spake2Client client = vectorClient();
        Deque<WolfPairing.HttpResult> polls = new ArrayDeque<>();
        polls.add(new WolfPairing.HttpResult(200, confirmJson(server.shareHex())));
        polls.add(new WolfPairing.HttpResult(200, pendingJson()));
        java.util.concurrent.atomic.AtomicInteger confirmCalls = new java.util.concurrent.atomic.AtomicInteger();
        WolfPairing.StatusFetcher fetcher = id -> polls.poll();
        WolfPairing.Confirmer error = (id, conf) -> {
            confirmCalls.incrementAndGet();
            return new WolfPairing.HttpResult(500, "server error");
        };
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> WolfPairing.awaitApproval(fetcher, error, client, REQUEST_ID, 5000, ms -> {}, () -> false));
        assertEquals("pair_error", e.getMessage());
        assertEquals(1, confirmCalls.get());
        assertEquals(1, polls.size());
    }

    @Test public void cancelledPairingThrows() {
        WolfPairing.Spake2Client client = vectorClient();
        WolfPairing.StatusFetcher fetcher = id -> new WolfPairing.HttpResult(200, pendingJson());
        WolfPairing.Confirmer never = (id, conf) -> {
            throw new AssertionError("unexpected confirm");
        };
        assertThrows(java.io.InterruptedIOException.class,
                () -> WolfPairing.awaitApproval(fetcher, never, client, REQUEST_ID, 5000, ms -> {}, () -> true));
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

    @Test public void inFlightApprovalFromCancelledAttemptDoesNotWriteConfig() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (java.io.InputStream input = Files.newInputStream(keystore)) {
            store.load(input, PASSWORD);
        }
        byte[] der = store.getCertificate("fixture").getEncoded();
        String requestId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        FakeServer server = new FakeServer(PIN, FP, NONCE, requestId, Y_EPH);
        WolfPairing.Spake2Client client = vectorClient();
        String serverShare = server.shareHex();
        client.confirmation(requestId, serverShare);
        String serverConf = server.confirmation(client.share(), "server");
        String oldToken = "o".repeat(32);
        String newToken = "n".repeat(32);
        String approvedOld = approvedJson(oldToken, HOST, serverConf);
        String approvedNew = approvedJson(newToken, HOST, serverConf);
        File target = new File(folder.getRoot(), "wolf-control.json");
        GamesActivity.PairingCoordinator coordinator = new GamesActivity.PairingCoordinator();
        GamesActivity.PairingAttempt first = coordinator.begin();
        java.util.concurrent.CountDownLatch fetchStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFetch = new java.util.concurrent.CountDownLatch(1);
        WolfPairing.StatusFetcher blocked = id -> {
            fetchStarted.countDown();
            try {
                if (!releaseFetch.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("latch timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("interrupted");
            }
            return new WolfPairing.HttpResult(200, approvedOld);
        };
        WolfPairing.Confirmer never = (id, conf) -> {
            throw new AssertionError("unexpected confirm");
        };
        WolfPairing.Sleeper noSleep = ms -> {};
        java.util.concurrent.atomic.AtomicReference<Boolean> firstPublished = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Exception> firstFailure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread firstThread = new Thread(() -> {
            try {
                firstPublished.set(GamesActivity.pollAndPublish(coordinator, first, blocked, never, client, requestId, 5000, noSleep, target, der));
            } catch (Exception e) {
                firstFailure.set(e);
            }
        });
        firstThread.start();
        // Consulta bloqueada com resposta em trânsito: cancela, reinicia e só então libera a aprovação atrasada.
        assertTrue(fetchStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        coordinator.cancel(first);
        GamesActivity.PairingAttempt second = coordinator.begin();
        releaseFetch.countDown();
        firstThread.join(5000);
        assertFalse(firstThread.isAlive());
        assertTrue(firstFailure.get() == null || firstFailure.get() instanceof java.io.InterruptedIOException);
        assertFalse(Boolean.TRUE.equals(firstPublished.get()));
        assertFalse(target.exists());
        // Mesmo com aprovação em mãos, a publicação da tentativa antiga é recusada após o reinício.
        assertFalse(coordinator.publishIfActive(first, target, WolfPairing.buildConfig(HOST, oldToken, der)));
        assertFalse(target.exists());
        // A tentativa nova usa o mesmo fluxo de produção e grava a própria configuração.
        boolean published = GamesActivity.pollAndPublish(coordinator, second, id -> new WolfPairing.HttpResult(200, approvedNew), never, client, requestId, 5000, noSleep, target, der);
        assertTrue(published);
        JSONObject stored = new JSONObject(new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
        assertEquals(newToken, stored.getString("token"));
        assertEquals(HOST, stored.getString("host_uuid"));
        assertNotNull(WolfControlClient.load(target));
    }
}

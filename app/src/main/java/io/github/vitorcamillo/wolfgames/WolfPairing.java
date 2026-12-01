package io.github.vitorcamillo.wolfgames;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONObject;

/** Pure pairing logic for the Wolf bridge (PIN + SPAKE2), testable on the JVM. */
final class WolfPairing {
    static final int PAIR_PORT = 47991;
    static final long POLL_INTERVAL_MS = 2000;
    static final long PAIR_TIMEOUT_MS = 120000;
    private static final int MAX_BODY = 16384;

    static final class ProbeResult {
        final byte[] der;
        final String fingerprint;
        ProbeResult(byte[] der, String fingerprint) { this.der = der; this.fingerprint = fingerprint; }
    }

    static final class Approved {
        final String hostUuid;
        final String token;
        Approved(String hostUuid, String token) { this.hostUuid = hostUuid; this.token = token; }
    }

    static final class HttpResult {
        final int status;
        final String body;
        HttpResult(int status, String body) { this.status = status; this.body = body; }
    }

    interface StatusFetcher {
        HttpResult fetch(String requestId) throws IOException;
    }

    interface Confirmer {
        HttpResult confirm(String requestId, String confirmationHex) throws IOException;
    }

    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    interface Cancelled {
        boolean isCancelled();
    }

    static String generatePin() { return generatePin(new SecureRandom()); }

    static String generatePin(SecureRandom random) {
        if (random == null) throw new IllegalArgumentException("no random");
        return String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1000000));
    }

    static String generateNonce() { return generateNonce(new SecureRandom()); }

    static String generateNonce(SecureRandom random) {
        if (random == null) throw new IllegalArgumentException("no random");
        byte[] raw = new byte[16];
        random.nextBytes(raw);
        return hex(raw);
    }

    static String sha256Hex(byte[] der) {
        if (der == null || der.length == 0) throw new IllegalArgumentException("no certificate");
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(der));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    /** SPAKE2 group: MODP 2048 bits (RFC 3526, grupo 14), G = 4, Q = (P-1)/2. */
    static final BigInteger SPAKE2_P = new BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AACAA68FFFFFFFFFFFFFFFF", 16);
    static final BigInteger SPAKE2_Q = SPAKE2_P.subtract(BigInteger.ONE).shiftRight(1);
    static final BigInteger SPAKE2_G = BigInteger.valueOf(4);
    static final BigInteger SPAKE2_M;
    static final BigInteger SPAKE2_N;
    static {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            SPAKE2_M = new BigInteger(1, sha.digest("wolf-control-spake2-v1/M".getBytes(StandardCharsets.US_ASCII))).modPow(BigInteger.valueOf(2), SPAKE2_P);
            SPAKE2_N = new BigInteger(1, sha.digest("wolf-control-spake2-v1/N".getBytes(StandardCharsets.US_ASCII))).modPow(BigInteger.valueOf(2), SPAKE2_P);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static final class Spake2Client {
        private final String pin;
        private final String fingerprintHex;
        private final String nonceHex;
        private final BigInteger ephemeral;
        private String requestId;
        private String expectedServer;

        Spake2Client(String pin, String fingerprintHex, String nonceHex, SecureRandom random) {
            this(pin, fingerprintHex, nonceHex, randomEphemeral(random));
        }

        Spake2Client(String pin, String fingerprintHex, String nonceHex, BigInteger ephemeral) {
            if (pin == null || !pin.matches("[0-9]{6}")) throw new IllegalArgumentException("bad pin");
            if (fingerprintHex == null || !fingerprintHex.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad fingerprint");
            if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad nonce");
            if (ephemeral == null || ephemeral.compareTo(BigInteger.ONE) < 0 || ephemeral.compareTo(SPAKE2_Q) >= 0)
                throw new IllegalArgumentException("bad ephemeral");
            this.pin = pin;
            this.fingerprintHex = fingerprintHex;
            this.nonceHex = nonceHex;
            this.ephemeral = ephemeral;
        }

        String share() {
            return pad512(shareBig());
        }

        String confirmation(String requestId, String serverShareHex) {
            String rid = uuid(requestId);
            BigInteger peer = decodeShare(serverShareHex);
            BigInteger w = passwordScalar();
            BigInteger secret = peer.multiply(SPAKE2_N.modPow(w, SPAKE2_P).modInverse(SPAKE2_P)).mod(SPAKE2_P).modPow(ephemeral, SPAKE2_P);
            if (secret.equals(BigInteger.ONE)) throw new IllegalArgumentException("bad share");
            byte[] key = sessionKey(fingerprintHex, nonceHex, shareBig(), peer, secret);
            String ours = confirmationHex(key, "client", rid, fingerprintHex, nonceHex);
            expectedServer = confirmationHex(key, "server", rid, fingerprintHex, nonceHex);
            this.requestId = rid;
            return ours;
        }

        boolean verifyServer(String requestId, String serverConfirmation) {
            if (this.requestId == null || expectedServer == null || serverConfirmation == null) return false;
            final String rid;
            try {
                rid = uuid(requestId);
            } catch (IllegalArgumentException e) {
                return false;
            }
            if (!rid.equals(this.requestId)) return false;
            return MessageDigest.isEqual(expectedServer.getBytes(StandardCharsets.US_ASCII),
                    serverConfirmation.getBytes(StandardCharsets.US_ASCII));
        }

        private BigInteger shareBig() {
            BigInteger w = passwordScalar();
            return SPAKE2_G.modPow(ephemeral, SPAKE2_P).multiply(SPAKE2_M.modPow(w, SPAKE2_P)).mod(SPAKE2_P);
        }

        private BigInteger passwordScalar() {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(("wolf-control-pake-v1|password|" + fingerprintHex + "|" + pin).getBytes(StandardCharsets.US_ASCII));
                BigInteger w = new BigInteger(1, digest).mod(SPAKE2_Q);
                return w.equals(BigInteger.ZERO) ? BigInteger.ONE : w;
            } catch (Exception e) {
                throw new IllegalStateException("SHA-256 missing", e);
            }
        }
    }

    private static BigInteger randomEphemeral(SecureRandom random) {
        if (random == null) throw new IllegalArgumentException("no random");
        int bits = SPAKE2_Q.bitLength();
        for (;;) {
            BigInteger x = new BigInteger(bits, random);
            if (x.compareTo(BigInteger.ONE) >= 0 && x.compareTo(SPAKE2_Q) < 0) return x;
        }
    }

    private static BigInteger decodeShare(String shareHex) {
        if (shareHex == null || !shareHex.matches("[0-9a-f]{512}")) throw new IllegalArgumentException("bad share");
        BigInteger y = new BigInteger(shareHex, 16);
        if (y.compareTo(BigInteger.ONE) <= 0 || y.compareTo(SPAKE2_P) >= 0) throw new IllegalArgumentException("bad share");
        if (!y.modPow(SPAKE2_Q, SPAKE2_P).equals(BigInteger.ONE)) throw new IllegalArgumentException("bad share");
        return y;
    }

    private static String pad512(BigInteger value) {
        String digits = value.toString(16);
        if (digits.length() > 512) throw new IllegalArgumentException("bad share");
        StringBuilder out = new StringBuilder(512);
        for (int i = digits.length(); i < 512; i++) out.append('0');
        return out.append(digits).toString();
    }

    private static byte[] to256(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length == 257 && raw[0] == 0) {
            byte[] out = new byte[256];
            System.arraycopy(raw, 1, out, 0, 256);
            return out;
        }
        if (raw.length <= 256) {
            byte[] out = new byte[256];
            System.arraycopy(raw, 0, out, 256 - raw.length, raw.length);
            return out;
        }
        throw new IllegalArgumentException("bad scalar");
    }

    private static byte[] sessionKey(String fingerprintHex, String nonceHex, BigInteger x, BigInteger y, BigInteger k) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write("wolf-control-pake-v1".getBytes(StandardCharsets.US_ASCII));
            out.write('|');
            out.write(fingerprintHex.getBytes(StandardCharsets.US_ASCII));
            out.write('|');
            out.write(nonceHex.getBytes(StandardCharsets.US_ASCII));
            out.write('|');
            out.write(to256(x));
            out.write('|');
            out.write(to256(y));
            out.write('|');
            out.write(to256(k));
            return MessageDigest.getInstance("SHA-256").digest(out.toByteArray());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    private static String confirmationHex(byte[] key, String side, String requestId, String fingerprintHex, String nonceHex) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] out = mac.doFinal((side + "|" + requestId + "|" + fingerprintHex + "|" + nonceHex).getBytes(StandardCharsets.US_ASCII));
            return hex(out);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 missing", e);
        }
    }

    static String sanitizeDeviceName(String model) {
        if (model == null) return "Android";
        StringBuilder kept = new StringBuilder();
        for (int i = 0; i < model.length(); i++) {
            char c = model.charAt(i);
            if (c >= 0x20 && c <= 0x7E) kept.append(c);
        }
        String out = kept.toString().trim();
        if (out.isEmpty()) return "Android";
        return out.length() > 40 ? out.substring(0, 40) : out;
    }

    static String pairRequestUrl(String ip) {
        if (ip == null || ip.isEmpty()) throw new IllegalArgumentException("bad ip");
        return "https://" + ip + ":" + PAIR_PORT + "/v1/pair/request";
    }

    static String pairStatusUrl(String ip, String requestId) {
        if (ip == null || ip.isEmpty()) throw new IllegalArgumentException("bad ip");
        uuid(requestId);
        return "https://" + ip + ":" + PAIR_PORT + "/v1/pair/status/" + requestId;
    }

    static JSONObject buildPairRequest(String deviceModel, String nonceHex, String pakeShareHex) {
        if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad nonce");
        if (pakeShareHex == null || !pakeShareHex.matches("[0-9a-f]{512}")) throw new IllegalArgumentException("bad share");
        String device = sanitizeDeviceName(deviceModel);
        try {
            return new JSONObject().put("device_name", device).put("nonce", nonceHex).put("pake_share", pakeShareHex);
        } catch (Exception e) {
            throw new IllegalArgumentException("bad pair request", e);
        }
    }

    static String pairConfirmUrl(String ip) {
        if (ip == null || ip.isEmpty()) throw new IllegalArgumentException("bad ip");
        return "https://" + ip + ":" + PAIR_PORT + "/v1/pair/confirm";
    }

    static JSONObject buildConfirm(String requestId, String nonceHex, String confirmationHex) {
        String id = uuid(requestId);
        if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad nonce");
        if (confirmationHex == null || !confirmationHex.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad confirmation");
        try {
            return new JSONObject().put("request_id", id).put("nonce", nonceHex).put("confirmation", confirmationHex);
        } catch (Exception e) {
            throw new IllegalArgumentException("bad confirm", e);
        }
    }

    static String parsePairRequest(String body) {
        try {
            JSONObject json = new JSONObject(body);
            String id = uuid(json.getString("request_id"));
            long expires = json.getLong("expires_in");
            if (expires <= 0) throw new IllegalArgumentException("bad expires_in");
            return id;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("bad pair response", e);
        }
    }

    static final class StatusResult {
        final String status;
        final String serverShare;
        final String hostUuid;
        final String token;
        final String serverConfirmation;
        StatusResult(String status, String serverShare, String hostUuid, String token, String serverConfirmation) {
            this.status = status;
            this.serverShare = serverShare;
            this.hostUuid = hostUuid;
            this.token = token;
            this.serverConfirmation = serverConfirmation;
        }
    }

    static StatusResult parseStatus(String body) {
        try {
            JSONObject json = new JSONObject(body);
            String status = json.getString("status");
            if ("pending".equals(status)) return new StatusResult("pending", null, null, null, null);
            if ("confirm".equals(status)) {
                String share = json.getString("server_share");
                if (share == null || !share.matches("[0-9a-f]{512}")) throw new IllegalArgumentException("bad server_share");
                return new StatusResult("confirm", share, null, null, null);
            }
            if (!"approved".equals(status)) throw new IllegalArgumentException("bad status");
            String token = json.getString("token");
            if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException("bad token");
            String host = uuid(json.getString("host_uuid"));
            String confirmation = json.getString("server_confirmation");
            if (confirmation == null || !confirmation.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad server_confirmation");
            return new StatusResult("approved", null, host, token, confirmation);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("bad status", e);
        }
    }

    static JSONObject buildConfig(String hostUuid, String token, byte[] serverDer) {
        String host = uuid(hostUuid);
        if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException("bad token");
        if (serverDer == null || serverDer.length == 0 || serverDer.length > 12000) throw new IllegalArgumentException("bad certificate");
        try {
            return new JSONObject().put("version", 1).put("host_uuid", host).put("token", token)
                    .put("server_certificate", Base64.getEncoder().encodeToString(serverDer));
        } catch (Exception e) {
            throw new IllegalArgumentException("bad config", e);
        }
    }

    static void writeConfig(File target, JSONObject config) throws IOException {
        if (target == null || config == null) throw new IOException("bad config");
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("no dir");
        byte[] bytes = config.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BODY) throw new IOException("config too large");
        File temp = File.createTempFile(".wolf-pairing-", ".tmp", parent);
        try {
            try (OutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
            }
            if (!temp.renameTo(target)) throw new IOException("cannot replace config");
        } finally {
            temp.delete();
        }
    }

    static SSLSocketFactory trustAllFactory() throws Exception {
        TrustManager[] trust = new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String auth) {}
            @Override public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String auth) {}
            @Override public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
        }};
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trust, new SecureRandom());
        return tls.getSocketFactory();
    }

    static ProbeResult probe(String ip, int timeoutMs) throws IOException {
        try {
            return probe(ip, timeoutMs, trustAllFactory());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("tls unavailable", e);
        }
    }

    static ProbeResult probe(String ip, int timeoutMs, SSLSocketFactory factory) throws IOException {
        if (ip == null || ip.isEmpty() || factory == null) throw new IOException("bad probe");
        SSLSocket socket = null;
        try {
            socket = (SSLSocket) factory.createSocket();
            socket.connect(new InetSocketAddress(ip, PAIR_PORT), Math.max(1, timeoutMs));
            socket.setSoTimeout(Math.max(1, timeoutMs));
            socket.startHandshake();
            Certificate[] chain = socket.getSession().getPeerCertificates();
            if (chain == null || chain.length == 0) throw new IOException("no certificate");
            byte[] der = chain[0].getEncoded();
            return new ProbeResult(der.clone(), sha256Hex(der));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("handshake failed", e);
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {}
            }
        }
    }

    static HttpResult postJson(String url, String body, SSLSocketFactory ssl) throws IOException {
        HttpsURLConnection connection = open(url, ssl);
        try {
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }
            return result(connection);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("pair post failed", e);
        } finally {
            connection.disconnect();
        }
    }

    static HttpResult getJson(String url, String nonce, SSLSocketFactory ssl) throws IOException {
        HttpsURLConnection connection = open(url, ssl);
        try {
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            if (nonce != null) connection.setRequestProperty("X-Pair-Nonce", nonce);
            return result(connection);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("pair status failed", e);
        } finally {
            connection.disconnect();
        }
    }

    static Approved awaitApproval(StatusFetcher fetcher, Confirmer confirmer, Spake2Client client, String requestId,
            long timeoutMs, Sleeper sleeper, Cancelled cancelled) throws IOException {
        if (fetcher == null || confirmer == null || client == null || requestId == null) throw new IOException("bad poll");
        uuid(requestId);
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        String lastShare = null;
        for (;;) {
            if (cancelled != null && cancelled.isCancelled()) throw new java.io.InterruptedIOException("cancelled");
            HttpResult response = fetcher.fetch(requestId);
            if (cancelled != null && cancelled.isCancelled()) throw new java.io.InterruptedIOException("cancelled");
            if (response.status == 200) {
                final StatusResult parsed;
                try {
                    parsed = parseStatus(response.body);
                } catch (IllegalArgumentException e) {
                    throw new IOException("protocol_error", e);
                }
                if ("approved".equals(parsed.status)) {
                    if (!client.verifyServer(requestId, parsed.serverConfirmation)) throw new IOException("protocol_error");
                    return new Approved(parsed.hostUuid, parsed.token);
                }
                if ("confirm".equals(parsed.status) && (lastShare == null || !lastShare.equals(parsed.serverShare))) {
                    final String ours;
                    try {
                        ours = client.confirmation(requestId, parsed.serverShare);
                    } catch (IllegalArgumentException e) {
                        throw new IOException("protocol_error", e);
                    }
                    lastShare = parsed.serverShare;
                    if (cancelled != null && cancelled.isCancelled()) throw new java.io.InterruptedIOException("cancelled");
                    HttpResult confirm = confirmer.confirm(requestId, ours);
                    if (confirm.status == 200) {
                        final boolean ok;
                        try {
                            JSONObject json = new JSONObject(confirm.body);
                            ok = "approved".equals(json.optString("status", null))
                                    && client.verifyServer(requestId, json.optString("server_confirmation", null));
                        } catch (Exception e) {
                            throw new IOException("protocol_error", e);
                        }
                        if (!ok) throw new IOException("protocol_error");
                        continue;
                    } else if (confirm.status == 401) {
                        // PIN errado no PC: espera o usuário digitar de novo e um share novo chegar.
                    } else if (confirm.status == 404) {
                        throw new IOException("not_concluded");
                    } else {
                        throw new IOException("pair_error");
                    }
                }
            } else if (response.status == 404) {
                throw new IOException("not_concluded");
            } else {
                throw new IOException("pair_error");
            }
            if (System.currentTimeMillis() >= deadline) throw new java.net.SocketTimeoutException("pair_timeout");
            try {
                if (sleeper != null) sleeper.sleep(POLL_INTERVAL_MS);
                else Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("cancelled");
            }
        }
    }

    private static HttpsURLConnection open(String url, SSLSocketFactory ssl) throws IOException {
        if (url == null || ssl == null) throw new IOException("bad url");
        try {
            HttpsURLConnection connection = (HttpsURLConnection) new java.net.URL(url).openConnection();
            connection.setSSLSocketFactory(ssl);
            connection.setHostnameVerifier((hostname, session) -> true);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(8000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            return connection;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("bad url", e);
        }
    }

    private static HttpResult result(HttpsURLConnection connection) throws IOException {
        int status;
        try {
            status = connection.getResponseCode();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("no status", e);
        }
        InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (input == null) return new HttpResult(status, "");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (bytes.size() + count > MAX_BODY) throw new IOException("response too large");
            bytes.write(buffer, 0, count);
        }
        return new HttpResult(status, new String(bytes.toByteArray(), StandardCharsets.UTF_8));
    }

    private static String uuid(String value) {
        if (value == null) throw new IllegalArgumentException("bad uuid");
        if (!value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) throw new IllegalArgumentException("bad uuid");
        return UUID.fromString(value).toString();
    }

    private static String hex(byte[] raw) {
        char[] digits = "0123456789abcdef".toCharArray();
        StringBuilder out = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            out.append(digits[(b >> 4) & 0xF]);
            out.append(digits[b & 0xF]);
        }
        return out.toString();
    }
}

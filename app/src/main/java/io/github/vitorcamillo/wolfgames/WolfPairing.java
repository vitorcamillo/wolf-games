package io.github.vitorcamillo.wolfgames;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

/** Pure pairing logic for the Wolf bridge (PIN + HMAC proof), testable on the JVM. */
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

    static String computeProof(String pin, String fingerprintHex, String nonceHex) {
        if (pin == null || !pin.matches("[0-9]{6}")) throw new IllegalArgumentException("bad pin");
        if (fingerprintHex == null || !fingerprintHex.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad fingerprint");
        if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad nonce");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pin.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            byte[] out = mac.doFinal((fingerprintHex + "|" + nonceHex).getBytes(StandardCharsets.US_ASCII));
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

    static JSONObject buildPairRequest(String deviceModel, String nonceHex, String proofHex) {
        if (nonceHex == null || !nonceHex.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("bad nonce");
        if (proofHex == null || !proofHex.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad proof");
        String device = sanitizeDeviceName(deviceModel);
        try {
            return new JSONObject().put("device_name", device).put("nonce", nonceHex).put("proof", proofHex);
        } catch (Exception e) {
            throw new IllegalArgumentException("bad pair request", e);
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

    /** Returns null while pending, the approval when approved, throws on anything else. */
    static Approved parseStatus(String body) {
        try {
            JSONObject json = new JSONObject(body);
            String status = json.getString("status");
            if ("pending".equals(status)) return null;
            if (!"approved".equals(status)) throw new IllegalArgumentException("bad status");
            String token = json.getString("token");
            if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException("bad token");
            return new Approved(uuid(json.getString("host_uuid")), token);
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

    static Approved awaitApproval(StatusFetcher fetcher, String requestId, long timeoutMs, Sleeper sleeper, Cancelled cancelled)
            throws IOException {
        if (fetcher == null || requestId == null) throw new IOException("bad poll");
        uuid(requestId);
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        for (;;) {
            if (cancelled != null && cancelled.isCancelled()) throw new java.io.InterruptedIOException("cancelled");
            HttpResult response = fetcher.fetch(requestId);
            if (cancelled != null && cancelled.isCancelled()) throw new java.io.InterruptedIOException("cancelled");
            if (response.status == 200) {
                try {
                    Approved approved = parseStatus(response.body);
                    if (approved != null) return approved;
                } catch (IllegalArgumentException e) {
                    throw new IOException("protocol_error", e);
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

/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.utils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonMappingException;

import net.bigtai.core.Utils;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import okio.Okio;

public class OkHttp3Util {

    private static final Logger logger = LoggerFactory.getLogger(OkHttp3Util.class);

    /**
     * Read/write timeout for sync/API calls, minutes. Overridable via system
     * property. The old flat 45-minute default turned any dead peer into a
     * multi-minute boot hang: a single TCP connect to an unreachable requester
     * parked the init thread (and with it serviceReady) far longer than the
     * mesh could keep producing.
     */
    public static long timeoutMinute = Long.getLong("bigtangle.httpTimeoutMinutes", 2);
    /**
     * Connect timeout, seconds. Establishing a TCP connection on a LAN mesh is
     * sub-second; anything longer means the peer is unreachable and the caller
     * must move on to the next requester immediately.
     */
    public static long connectTimeoutSec = Long.getLong("bigtangle.httpConnectTimeoutSec", 15);
    /**
     * Short timeout for CONSENSUS-PATH calls (gossip of attestations/beacons).
     * A stalled peer must fail fast: these calls run on the single duty
     * executor, so blocking here for minutes freezes slot ticks and stalls
     * finality mesh-wide.
     */
    public static long gossipTimeoutSec = 5;
    private static OkHttpClient client = null;
    private static OkHttpClient gossipClient = null;
    public static String pubkey;
    public static String signHex;
    public static String contentHex;

    /*
     * same method, but it will call next server, if last server failed to
     * return result
     */
    public static byte[] post(String[] url, byte[] b) throws IOException {
        return post(url, b, 0);
    }

    public static byte[] post(String[] url, byte[] b, int number) throws IOException {

        if (number < url.length) {
            try {
                return post(url[number], b);
            } catch (IOException | RuntimeException e) {
                number += 1;
                return post(url, b, number);
            }
        } else {
            throw new RuntimeException("all servers are failed:  " + Arrays.toString(url));
        }
    }

    public static byte[] post(String[] url, String b) throws IOException {
        return post(url, b, 0);
    }

    public static byte[] post(String[] url, String b, int number) throws IOException {

        if (number < url.length) {
            try {
                return postAndGetBlock(url[number], b);
            } catch (IOException | RuntimeException e) {
                number += 1;
                return post(url, b, number);
            }
        } else {
            throw new RuntimeException("all servers are failed:  " + Arrays.toString(url));
        }
    }

    public static byte[] post(String url, byte[] b) throws IOException {
        logger.debug("start:  " + url);
        OkHttpClient client = getOkHttpClient();
        RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream"), b);
        Request request = new Request.Builder().url(url).post(body).build();
        Response response = client.newCall(request).execute();
        try {
            if (!response.isSuccessful()) {
                throw new RuntimeException("Server:" + url + "  HTTP  Error: " + response);
            }

            byte[] resp = decompressCapped(readBodyCapped(response, url), url);
            // logger.debug(resp);
            checkResponse(resp, url);
            return resp;

        } finally {
            // client.cache().close();
            response.close();
            response.body().close();
        }
    }

    @SuppressWarnings("unchecked")
    public static byte[] postAndGetBlock(String url, String s) throws IOException {

        HashMap<String, Object> result = Json.jsonmapper().readValue(postString(url, s), HashMap.class);
        String dataHex = (String) result.get("dataHex");
        if (dataHex != null) {
            return Utils.HEX.decode(dataHex);
        } else {
            return null;
        }

    }

    /**
     * R4 (2026-12-17 review): cap a response so one peer cannot force an
     * unbounded allocation. Applies to the compressed body and the decompressed
     * result.
     */
    private static byte[] readBodyCapped(Response response, String url) throws IOException {
        long max = Long.getLong("bigtangle.httpMaxResponseBytes", 64L << 20);
        okhttp3.ResponseBody body = response.body();
        if (body == null) {
            return new byte[0];
        }
        long declared = body.contentLength();
        if (declared > max) {
            throw new IOException("response from " + url + " is too large: " + declared + " bytes");
        }
        try (java.io.InputStream in = body.byteStream();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                total += read;
                if (total > max) {
                    throw new IOException("response from " + url + " exceeds " + max + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static byte[] decompressCapped(byte[] compressed, String url) throws IOException {
        byte[] result = decompressIfNeeded(compressed);
        long max = Long.getLong("bigtangle.httpMaxResponseBytes", 64L << 20);
        if (result != null && result.length > max) {
            throw new IOException("decompressed response from " + url + " exceeds " + max + " bytes");
        }
        return result;
    }

    public static byte[] postString(String url, String s) throws IOException {
        logger.debug("start:  " + url );
        OkHttpClient client = getOkHttpClient();
        RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream; charset=utf-8"), s);
        Request request = new Request.Builder().url(url).post(body).build();
        Response response = client.newCall(request).execute();

        try {
            if (!response.isSuccessful()) {
                throw new RuntimeException("Server:" + url + "  HTTP  Error: " + response);
            }
            byte[] resp = decompressCapped(readBodyCapped(response, url), url);
            checkResponse(resp, url);
            return resp;
        } finally {
            response.close();
            response.body().close();
        }
    }

    /**
     * {@code postString} with failover: tries each URL in order, moving to the
     * next on any error (connect failure, non-2xx, or an error envelope). Throws
     * only when every endpoint fails.
     */
    public static byte[] postString(String[] urls, String s) throws IOException {
        return postString(urls, s, 0);
    }

    private static byte[] postString(String[] urls, String s, int number) throws IOException {
        if (number < urls.length) {
            try {
                return postString(urls[number], s);
            } catch (IOException | RuntimeException e) {
                return postString(urls, s, number + 1);
            }
        }
        throw new RuntimeException("all servers are failed:  " + Arrays.toString(urls));
    }

    /**
     * The PoS servers gzip their response bodies but (for compatibility with the
     * older OkHttp client) do NOT set Content-Encoding: gzip, so OkHttp does not
     * transparently decompress them. Sniff for the gzip magic header and
     * decompress with the JDK gunzip before handing the body to Jackson.
     */
    public static byte[] decompressIfNeeded(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length <= 2 || bytes[0] != (byte) 0x1f || bytes[1] != (byte) 0x8b) {
            return bytes;
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes));
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public static void checkResponse(byte[] resp, String url)
            throws JsonParseException, JsonMappingException, IOException {

        if ( resp ==null)
            return;
        @SuppressWarnings("unchecked")
        HashMap<String, Object> result2 = Json.jsonmapper().readValue(resp, HashMap.class);
        if (result2.get("errorcode") != null) {
            int error = (Integer) result2.get("errorcode");
            if (error > 0) {
                if (result2.get("message") == null) {
                    throw new RuntimeException("Server:" + url + " Server Error: " + error);
                } else {

                    throw new RuntimeException("Server:" + url + " Server Error: " + result2.get("message"));
                }
            }
        }
    }

    private static OkHttpClient getOkHttpClient() {
        if (client == null)
            client = getUnsafeOkHttpClient();
        return client;

    }

    /**
     * Client for consensus-path gossip with short timeouts: fail fast on a
     * stalled peer instead of blocking the duty thread.
     */
    public static OkHttpClient getGossipClient() {
        if (gossipClient == null)
            gossipClient = getUnsafeOkHttpClient(gossipTimeoutSec, TimeUnit.SECONDS);
        return gossipClient;
    }

    /**
     * Gossip post: like {@link #post(String, byte[])} but bounded by
     * {@link #gossipTimeoutSec}. Failures are expected and must be handled by
     * the caller (best-effort broadcast).
     */
    public static byte[] postGossip(String url, byte[] b) throws IOException {
        logger.debug("gossip start:  {}", url);
        OkHttpClient gclient = getGossipClient();
        RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream"), b);
        Request request = new Request.Builder().url(url).post(body).build();
        Response response = gclient.newCall(request).execute();
        try {
            if (!response.isSuccessful()) {
                throw new RuntimeException("Server:" + url + "  HTTP  Error: " + response);
            }
            byte[] resp = decompressCapped(readBodyCapped(response, url), url);
            checkResponse(resp, url);
            return resp;
        } finally {
            response.close();
            response.body().close();
        }
    }

    /**
     * Gossip post with failover across {@code url}s (first success wins),
     * each attempt bounded by {@link #gossipTimeoutSec}.
     */
    public static byte[] postGossip(String[] urls, byte[] b) throws IOException {
        return postGossip(urls, b, 0);
    }

    private static byte[] postGossip(String[] urls, byte[] b, int number) throws IOException {
        if (number < urls.length) {
            try {
                return postGossip(urls[number], b);
            } catch (IOException | RuntimeException e) {
                return postGossip(urls, b, number + 1);
            }
        }
        throw new RuntimeException("all servers are failed:  " + Arrays.toString(urls));
    }

    public static OkHttpClient getUnsafeOkHttpClient() {
        return getUnsafeOkHttpClient(timeoutMinute, TimeUnit.MINUTES);
    }

    public static OkHttpClient getUnsafeOkHttpClient(long timeout, TimeUnit unit) {
        try {

            X509TrustManager tr = new X509TrustManager() {
                @Override
                public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType)
                        throws CertificateException {
                }

                @Override
                public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType)
                        throws CertificateException {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }

            };

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[] { tr }, null);
            SSLSocketFactory sslSocketFactory = sslContext.getSocketFactory();

            OkHttpClient client = new OkHttpClient.Builder().sslSocketFactory(sslSocketFactory, tr)
                    .hostnameVerifier(new HostnameVerifier() {
                        @Override
                        public boolean verify(String hostname, SSLSession session) {
                            return true;
                        }
                    }).connectTimeout(connectTimeoutSec, TimeUnit.SECONDS).writeTimeout(timeout, unit)
                    .addInterceptor(new BasicAuthInterceptor(pubkey, signHex, contentHex))
                    .readTimeout(timeout, unit)
                    // R4 (2026-12-17 review): bound the WHOLE call, not just
                    // each read. A peer that trickles a response body under the
                    // read timeout could otherwise hold the sync worker forever.
                    .callTimeout(timeout, unit).build();
            return client;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * This interceptor compresses the HTTP request body. Many webservers can't
     * handle this!
     */

    public static byte[] post(String url, byte[] b, String header) throws IOException {
        logger.debug("start:  " + url);
        OkHttpClient client = getOkHttpClient();
        RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream"), b);
        Request request = new Request.Builder().url(url).post(body).addHeader("accessToken", header).build();

        Response response = client.newCall(request).execute();
        try {
            if (!response.isSuccessful()) {
                throw new RuntimeException("Server:" + url + "  HTTP  Error: " + response);
            }

            byte[] resp = decompressCapped(readBodyCapped(response, url), url);
            // logger.debug(resp);
            checkResponse(resp, url);
            return resp;

        } finally {
            // client.cache().close();
            response.close();
            response.body().close();
        }
    }

    public static byte[] postString(String url, String s, String header) throws IOException {
        logger.debug(url);
        logger.debug(header);
        OkHttpClient client = getOkHttpClient();
        RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream; charset=utf-8"), s);
        Request request = new Request.Builder().url(url).addHeader("accessToken", header).post(body).build();
        Response response = client.newCall(request).execute();

        try {
            if (!response.isSuccessful()) {
                throw new RuntimeException("Server:" + url + "  HTTP  Error: " + response);
            }
            byte[] resp = decompressCapped(readBodyCapped(response, url), url);
            checkResponse(resp, url);
            return resp;
        } finally {
            response.close();
            response.body().close();
        }
    }

    public static byte[] postAndGetBlock(String url, String s, String header) throws IOException {
        // return response.body().bytes();
        byte[] resp = postString(url, s, header);
        if (resp == null)
            return null;

        @SuppressWarnings("unchecked")
        HashMap<String, Object> result = Json.jsonmapper().readValue(resp, HashMap.class);
        String dataHex = (String) result.get("dataHex");
        if (dataHex != null) {
            return Utils.HEX.decode(dataHex);
        } else {
            return null;
        }
    }

}

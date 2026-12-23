package org.gorpipe.security.cred;

import org.gorpipe.util.JsonUtils;
import org.gorpipe.exceptions.GorSystemException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Common json/http service client
 * <p>
 * Created by villi on 30/03/16.
 */
public class HttpJsonServiceClient {
    private static final Logger log = LoggerFactory.getLogger(HttpJsonServiceClient.class);

    private String httpPath;
    private int resultLimit = DEFAULT_RESULT_LIMIT;
    private String user;
    private String password;
    private String bearerToken;
    protected static final int DEFAULT_RESULT_LIMIT = 128 * 1024 * 1024; // 128MB
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 10_000;
    private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
    private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
    private String authPar;
    private String authVal;


    public HttpJsonServiceClient() {

    }

    public HttpJsonServiceClient(String httpPath) {
        this.httpPath = httpPath;
    }

    /**
     * Set http path
     */
    public void setHttpPath(String httpPath) {
        this.httpPath = httpPath;
    }


    /**
     * Set connect and read timeouts. A non-positive value (which HttpURLConnection treats as "wait forever") keeps
     * the default.
     */
    public void setTimeouts(int connectTimeoutMs, int readTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
        this.readTimeoutMs = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_READ_TIMEOUT_MS;
    }

    public Map<String, Object> jsonGet(String path) throws IOException {
        log.debug("jsonGet on path {}", redactPath(path));
        return readJsonInput(createUrlConnection(path));
    }

    public Map<String, Object> jsonPost(String path, Map<String, Object> data) throws IOException {
        return jsonPost(path, JsonUtils.toJson(data));
    }

    public Map<String, Object> jsonPost(String path, String json) throws IOException {
        log.debug("jsonPost on path {}", redactPath(path));
        HttpURLConnection conn = createUrlConnection(path);
        try {
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(json.getBytes());
            }

            return readJsonInput(conn);
        } finally {
            conn.disconnect();
        }
    }

    protected Map<String, Object> readJsonInput(HttpURLConnection conn) throws IOException {
        String data = readInput(conn);
        // The body can hold credentials, keep it out of the log.
        log.debug("Response data length: {}", data.length());
        try {
            return JsonUtils.parseJson(data);
        } catch (IllegalArgumentException e) {
            // Not the body itself: it can hold credentials.
            throw new IOException("Cannot parse response as json, response length: " + data.length());
        } finally {
            conn.disconnect();
        }
    }

    protected HttpURLConnection createUrlConnection(String path) throws IOException {
        final HttpURLConnection http = (HttpURLConnection) new URL(makeUrl(path)).openConnection();
        http.setInstanceFollowRedirects(true);
        http.setConnectTimeout(connectTimeoutMs);
        http.setReadTimeout(readTimeoutMs);
        if (user != null) {
            final String userPassword = user + ":" + password;
            final String encoding = Base64.getEncoder().encodeToString(userPassword.getBytes());
            http.setRequestProperty("Authorization", "Basic " + encoding);
        } else if (bearerToken != null) {
            http.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        return http;
    }

    protected String readInput(HttpURLConnection conn) throws IOException {
        try (InputStream stream = conn.getInputStream()) {
            String result = readString(stream, resultLimit);
            if (result.length() >= resultLimit) {
                throw new GorSystemException("Result exceeded max result size of " + resultLimit, null);
            }
            return result;
        } catch (SocketTimeoutException e) {
            // Don't touch the connection again: reading the response message would wait another full timeout.
            throw e;
        } catch (IOException e) {
            InputStream ie = conn.getErrorStream();
            String headerinfo = conn.getHeaderFields().entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue()).collect(Collectors.joining("\n"));
            String str = ie == null ? headerinfo : headerinfo + "\n" + new BufferedReader(new InputStreamReader(ie)).lines().collect(Collectors.joining());
            throw new IOException(conn.getResponseMessage() + ": " + str, withoutQueryString(e));
        }
    }

    /**
     * The path with credentials removed: the app session key is a path segment (api/app_sessions/&lt;key&gt;) and
     * the query string can hold the authentication parameter.
     */
    static String redactPath(String path) {
        if (path == null) {
            return null;
        }
        return path.replaceAll("(app_sessions/)[^/?\\s]+", "$1...").replaceAll("\\?\\S*", "?...");
    }

    /**
     * The same failure with the query string and app session key cut from its message: HttpURLConnection puts the
     * url there, and the query string can hold the authentication parameter. A failure without either is returned
     * as is, and a FileNotFoundException (a 404) stays one, as callers tell failures apart by type.
     */
    static IOException withoutQueryString(IOException e) {
        if (e.getMessage() == null || !(e.getMessage().contains("?") || e.getMessage().contains("app_sessions/"))) {
            return e;
        }
        String message = redactPath(e.getMessage());
        IOException clean = e instanceof FileNotFoundException
                ? new FileNotFoundException(message)
                : new IOException(e.getClass().getName() + ": " + message);
        clean.setStackTrace(e.getStackTrace());
        return clean;
    }

    private static String readString(InputStream stream, int maxLength) throws IOException {
        byte[] buf = new byte[maxLength];
        int read = readToBuffer(stream, buf, 0, maxLength);
        return new String(buf, 0, read);
    }

    private static int readToBuffer(InputStream stream, byte[] buf, int offset, int length) throws IOException {
        int totalread = 0;
        int read;
        do {
            read = stream.read(buf, offset + totalread, length - totalread);
            if (read > 0) {
                totalread += read;
            }
        } while (read > 0);
        if (totalread > 0) {
            return totalread;
        }
        // Return same value as from underlying stream - 0 or -1
        return read;
    }

    protected String makeUrl(String path) {
        if (authPar != null) {
            String authArg = authPar + "=" + authVal;
            if (path.contains("?")) {
                path = path + "&" + authArg;
            } else {
                path = path + "?" + authArg;
            }
        }
        return httpPath + path;
    }

    public void setBearerToken(String token) {
        if (token != null) {
            log.debug("Using bearer token");
        }
        this.bearerToken = token;
    }

    public void setBasicAuthentication(String user, String password) {
        if (user != null) {
            log.debug("Using basic authentication with user {}", user);
        }
        this.user = user;
        this.password = password;
    }

    public void setParameterAuthentication(String par, String val) {
        if (par != null) {
            log.debug("Using parameter authentication with par {}", par);
        }
        this.authPar = par;
        this.authVal = val;
    }
}

package com.intrafleettech.ops;

import org.springframework.stereotype.Component;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Reads the public HTTPS certificate the way a browser meets it: how many days it has left, and whether it would
 * be accepted for the name (progress.md P6-4). The proxy renews certificates by itself; this notices when that has
 * stopped working, before the browsers do.
 */
@Component
public class CertificateCheck {

    private static final int TIMEOUT_MS = 5_000;
    private static final Duration KEEP_GOOD = Duration.ofHours(6);
    private static final Duration KEEP_BAD = Duration.ofMinutes(10);

    private record Cached(String key, Instant at, HealthSnapshot.Certificate result) {
    }

    private volatile Cached cached;

    /** The last reading, taken again when it is old. A certificate changes rarely, so most calls cost nothing. */
    public HealthSnapshot.Certificate cached(String host, String connect) {
        String key = host + "|" + connect;
        Cached c = cached;
        if (c != null && c.key().equals(key)) {
            boolean good = c.result().daysLeft() != null && !Boolean.FALSE.equals(c.result().trusted());
            if (Duration.between(c.at(), Instant.now()).compareTo(good ? KEEP_GOOD : KEEP_BAD) < 0) {
                return c.result();
            }
        }
        HealthSnapshot.Certificate result = read(host, connect);
        cached = new Cached(key, Instant.now(), result);
        return result;
    }

    /**
     * @param host    the name the certificate must be valid for
     * @param connect {@code host:port} to connect to; null means the name itself on port 443
     */
    public HealthSnapshot.Certificate read(String host, String connect) {
        String address = host;
        int port = 443;
        if (connect != null) {
            int colon = connect.lastIndexOf(':');
            address = colon < 0 ? connect : connect.substring(0, colon);
            port = colon < 0 ? 443 : Integer.parseInt(connect.substring(colon + 1));
        }
        try {
            // First as a browser would: the chain must lead to a known authority and match the name.
            X509Certificate certificate = handshake(SSLContext.getDefault(), host, address, port, true);
            return new HealthSnapshot.Certificate(host, daysLeft(certificate), true, null);
        } catch (javax.net.ssl.SSLException refused) {
            // Then without judging it, only to read the expiry date. Nothing is sent over this connection.
            try {
                SSLContext lenient = SSLContext.getInstance("TLS");
                lenient.init(null, new TrustManager[] {ACCEPT_TO_READ}, null);
                X509Certificate certificate = handshake(lenient, host, address, port, false);
                return new HealthSnapshot.Certificate(host, daysLeft(certificate), false, brief(refused));
            } catch (Exception e) {
                return new HealthSnapshot.Certificate(host, null, null, brief(e));
            }
        } catch (Exception e) {
            return new HealthSnapshot.Certificate(host, null, null, brief(e));
        }
    }

    private static X509Certificate handshake(SSLContext context, String host, String address, int port,
                                             boolean checkName) throws Exception {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(address, port), TIMEOUT_MS);
            plain.setSoTimeout(TIMEOUT_MS);
            try (SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true)) {
                SSLParameters parameters = tls.getSSLParameters();
                // Asked for by name even when we connect to the proxy's internal address.
                parameters.setServerNames(List.of(new SNIHostName(host)));
                if (checkName) {
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                }
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                return (X509Certificate) tls.getSession().getPeerCertificates()[0];
            }
        }
    }

    private static long daysLeft(X509Certificate certificate) {
        return Duration.between(Instant.now(), certificate.getNotAfter().toInstant()).toDays();
    }

    private static String brief(Exception e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    /** Accepts any certificate, and is used for one thing only: reading the expiry date of one already refused. */
    private static final X509TrustManager ACCEPT_TO_READ = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };
}

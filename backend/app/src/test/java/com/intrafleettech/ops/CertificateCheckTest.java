package com.intrafleettech.ops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The certificate check against a real TLS listener with a certificate nobody vouches for (P6-4). */
class CertificateCheckTest {

    private static final char[] PASSWORD = "test-only".toCharArray();

    /** A self-signed certificate for the given name, made with the JDK's own keytool. */
    private static SSLContext selfSigned(Path directory, String name, int validDays) throws Exception {
        Path store = directory.resolve("server.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-validity",
                String.valueOf(validDays), "-dname", "CN=" + name, "-ext", "SAN=dns:" + name, "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD))
                .redirectErrorStream(true).start();
        String output = new String(keytool.getInputStream().readAllBytes());
        assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).as(output).isTrue();
        assertThat(keytool.exitValue()).as(output).isZero();

        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, PASSWORD);
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        return context;
    }

    @Test
    void anUntrustedCertificateIsReportedWithItsDaysLeft(@TempDir Path directory) throws Exception {
        SSLContext context = selfSigned(directory, "fleet.example.test", 10);
        try (SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0)) {
            Thread accept = Thread.ofVirtual().start(() -> {
                // Two handshakes: the strict one, which the client abandons, and the one that only reads the date.
                for (int i = 0; i < 2; i++) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5_000);
                        client.getInputStream().read();
                    } catch (Exception ignored) {
                        // the client closing mid-handshake is the expected outcome of the first attempt
                    }
                }
            });
            HealthSnapshot.Certificate result = new CertificateCheck()
                    .read("fleet.example.test", "127.0.0.1:" + server.getLocalPort());
            accept.join(10_000);

            assertThat(result.host()).isEqualTo("fleet.example.test");
            assertThat(result.trusted()).isFalse();
            assertThat(result.problem()).isNotBlank();
            assertThat(result.daysLeft()).isBetween(8L, 10L);
        }
    }

    @Test
    void anUnreachableSiteIsAProblemNotAVerdict() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        HealthSnapshot.Certificate result = new CertificateCheck().read("fleet.example.test", "127.0.0.1:" + closed);
        assertThat(result.daysLeft()).isNull();
        assertThat(result.trusted()).isNull();
        assertThat(result.problem()).isNotBlank();
    }
}

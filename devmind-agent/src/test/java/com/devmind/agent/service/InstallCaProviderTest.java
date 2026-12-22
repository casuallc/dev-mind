package com.devmind.agent.service;

import com.devmind.agent.config.AgentProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.Environment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link InstallCaProvider}：显式 PEM 优先、keystore 自签链导出、公开信任判定与无配置兜底。
 */
class InstallCaProviderTest {

    @TempDir
    Path dir;

    private final AgentProperties props = new AgentProperties();
    private final Environment env = mock(Environment.class);

    private InstallCaProvider provider() {
        return new InstallCaProvider(props, env);
    }

    @Test
    void emptyWhenNothingConfigured() {
        assertTrue(provider().installCaPem().isEmpty());
    }

    @Test
    void explicitPemFileWins() throws Exception {
        String pem = "-----BEGIN CERTIFICATE-----\nQUJD\n-----END CERTIFICATE-----\n";
        Path ca = dir.resolve("proxy-ca.pem");
        Files.writeString(ca, pem);
        props.setInstallCaFile(ca.toString());
        // 即使服务端有 keystore，显式配置也优先（返回值做了首尾空白归一化）
        when(env.getProperty("server.ssl.key-store")).thenReturn(dir.resolve("x.p12").toString());
        assertEquals(Optional.of(pem.trim()), provider().installCaPem());
    }

    @Test
    void nonPemExplicitFileIsIgnored() throws Exception {
        Path ca = dir.resolve("not-a-ca.txt");
        Files.writeString(ca, "hello");
        props.setInstallCaFile(ca.toString());
        assertTrue(provider().installCaPem().isEmpty());
    }

    @Test
    void selfSignedKeyStoreChainIsExported() throws Exception {
        Path p12 = generateSelfSignedP12();
        Optional<String> pem = provider().deriveFromKeyStore(p12.toString(), "changeit", "PKCS12");
        assertTrue(pem.isPresent());
        assertTrue(pem.get().startsWith("-----BEGIN CERTIFICATE-----\n"));
        assertTrue(pem.get().contains("-----END CERTIFICATE-----"));
    }

    @Test
    void missingKeyStoreFileIsIgnored() {
        assertTrue(provider().deriveFromKeyStore(dir.resolve("absent.p12").toString(), "x", null).isEmpty());
    }

    /** 用 JDK 自带 keytool 真生成自签 PKCS12（RSA），避免引入额外证书生成依赖。 */
    private Path generateSelfSignedP12() throws Exception {
        Path p12 = dir.resolve("tls.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "keytool.exe" : "keytool").toString();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "tls",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "30",
                "-dname", "CN=devmind-test", "-ext", "SAN=dns:localhost",
                "-storetype", "PKCS12", "-keystore", p12.toString(),
                "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), "keytool 失败: " + out);
        return p12;
    }
}

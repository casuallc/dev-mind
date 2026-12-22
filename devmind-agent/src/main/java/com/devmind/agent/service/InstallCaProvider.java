package com.devmind.agent.service;

import com.devmind.agent.config.AgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.ResourceUtils;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * CAP-121 FR-11：install-script 内置 CA 的提供方。安装期包下载与 runner 运行期 WSS
 * 都用它校验，操作者无需再手工准备 PEM；脚本 -CAFile/--ca-file 仍可覆盖。
 *
 * <p>来源按优先级：①{@code devmind.agent.install-ca-file} 显式 PEM（反代终止 TLS 时运维
 * 指向代理 CA）；②服务端自身 {@code server.ssl.key-store} 证书链——先经 JVM 默认信任库
 * 验证，不受信（自签/私有 CA）才导出整条链，公开 CA 不注入；③皆不满足返回空。
 * 结果进程内缓存，证书更换需重启生效。</p>
 */
@Component
public class InstallCaProvider {

    private static final Logger log = LoggerFactory.getLogger(InstallCaProvider.class);

    private final AgentProperties props;
    private final Environment env;
    /** 缓存的解析结果；null=未解析 */
    private volatile Optional<String> cached;

    public InstallCaProvider(AgentProperties props, Environment env) {
        this.props = props;
        this.env = env;
    }

    /** 安装脚本应内置的 CA PEM；不需要（公开 CA/纯 HTTP/未配置）或解析失败时为空。 */
    public Optional<String> installCaPem() {
        Optional<String> result = cached;
        if (result == null) {
            synchronized (this) {
                if (cached == null) {
                    cached = resolve();
                }
                result = cached;
            }
        }
        return result;
    }

    private Optional<String> resolve() {
        String explicit = props.getInstallCaFile();
        if (explicit != null && !explicit.isBlank()) {
            try {
                String pem = Files.readString(new File(explicit).toPath(), StandardCharsets.US_ASCII).trim();
                if (!pem.contains("BEGIN CERTIFICATE")) {
                    log.warn("[install-ca] {} 不是 PEM 证书文件，忽略内置 CA", explicit);
                    return Optional.empty();
                }
                log.info("[install-ca] 安装脚本内置 CA 来自显式配置 {}", explicit);
                return Optional.of(pem);
            } catch (Exception e) {
                log.warn("[install-ca] 读取 install-ca-file {} 失败，忽略内置 CA：{}", explicit, e.getMessage());
                return Optional.empty();
            }
        }
        String keyStore = env.getProperty("server.ssl.key-store");
        if (keyStore == null || keyStore.isBlank()) {
            return Optional.empty();
        }
        return deriveFromKeyStore(keyStore, env.getProperty("server.ssl.key-store-password"),
                env.getProperty("server.ssl.key-store-type"));
    }

    /**
     * 从 TLS keystore 导出证书链：默认信任库已信任（公开 CA）返回空；自签/私有 CA 返回
     * 整条链的 PEM。独立成包私有方法便于单测。
     */
    Optional<String> deriveFromKeyStore(String keyStorePath, String password, String type) {
        try {
            char[] pass = password == null || password.isBlank() ? null : password.toCharArray();
            KeyStore ks = KeyStore.getInstance(type != null && !type.isBlank() ? type : inferType(keyStorePath));
            File file = ResourceUtils.getFile(keyStorePath);
            try (InputStream in = new FileInputStream(file)) {
                ks.load(in, pass);
            }
            List<X509Certificate> chain = firstChain(ks);
            if (chain.isEmpty()) {
                log.warn("[install-ca] keystore {} 中找不到证书链，忽略内置 CA", keyStorePath);
                return Optional.empty();
            }
            if (trustedByDefault(chain)) {
                log.info("[install-ca] {} 证书链已被公开根信任，安装脚本不内置 CA", keyStorePath);
                return Optional.empty();
            }
            log.info("[install-ca] {} 为自签/私有 CA 链（{} 张证书），安装脚本将内置", keyStorePath, chain.size());
            return Optional.of(toPem(chain));
        } catch (Exception e) {
            log.warn("[install-ca] 从 keystore {} 导出 CA 失败，忽略内置 CA：{}", keyStorePath, e.getMessage());
            return Optional.empty();
        }
    }

    private static String inferType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".p12") || lower.endsWith(".pfx") ? "PKCS12" : KeyStore.getDefaultType();
    }

    /** 取首个私钥条目的证书链；无私钥条目退回首个纯证书条目（导出为单张链）。 */
    private static List<X509Certificate> firstChain(KeyStore ks) throws Exception {
        List<X509Certificate> fallback = List.of();
        Enumeration<String> aliases = ks.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (ks.isKeyEntry(alias)) {
                Certificate[] chain = ks.getCertificateChain(alias);
                if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate) {
                    List<X509Certificate> out = new ArrayList<>(chain.length);
                    for (Certificate c : chain) {
                        if (c instanceof X509Certificate x509) {
                            out.add(x509);
                        }
                    }
                    return out;
                }
            } else if (fallback.isEmpty() && ks.getCertificate(alias) instanceof X509Certificate x509) {
                fallback = List.of(x509);
            }
        }
        return fallback;
    }

    /** 用 JVM 默认信任库验证链：通过=公开 CA（目标机系统根可验），抛异常=自签/私有。 */
    private static boolean trustedByDefault(List<X509Certificate> chain) {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            for (var tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    String authType = chain.get(0).getPublicKey().getAlgorithm();
                    x509.checkServerTrusted(chain.toArray(X509Certificate[]::new), authType);
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String toPem(List<X509Certificate> chain) throws Exception {
        Base64.Encoder encoder = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
        StringBuilder sb = new StringBuilder();
        for (X509Certificate cert : chain) {
            sb.append("-----BEGIN CERTIFICATE-----\n")
                    .append(encoder.encodeToString(cert.getEncoded()))
                    .append("\n-----END CERTIFICATE-----\n");
        }
        return sb.toString();
    }
}

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Writes the note that Swarm's update check reads: which build an installer is,
 * signed with the APK's key. For swarm.apk it's swarm.apk.update, beside it.
 * Swarm accepts no other key (core, Updates.kt).
 *
 * Usage: java SignUpdate.java <installer> <version> <build>
 * The key comes from SWARM_SIGNING_KEY, as for the APK. See README > Releases.
 */
public class SignUpdate {
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]).toAbsolutePath();
        String version = args[1];
        int build = Integer.parseInt(args[2]);
        if (!version.matches("\\d+\\.\\d+\\.\\d+(-[a-z]+\\.\\d+)?")) throw new IllegalArgumentException("Bad version: " + version);

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        String about = "{\"file\": \"%s\", \"version\": \"%s\", \"build\": %d, \"size\": %d, \"sha256\": \"%s\"}"
            .formatted(file.getFileName(), version, build, Files.size(file), HexFormat.of().formatHex(digest.digest()));
        byte[] signed = about.getBytes(StandardCharsets.UTF_8);

        String secret = System.getenv("SWARM_SIGNING_KEY");
        if (secret == null || secret.isEmpty()) throw new IllegalStateException("SWARM_SIGNING_KEY is not set");
        char[] password = "swarm-release".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(new ByteArrayInputStream(Base64.getMimeDecoder().decode(secret)), password);
        PrivateKey key = (PrivateKey) keys.getKey("swarm", password);
        Certificate certificate = keys.getCertificate("swarm");
        if (key == null || certificate == null) throw new IllegalStateException("The key file has no key named swarm");

        Signature signer = Signature.getInstance(key.getAlgorithm().equals("EC") ? "SHA256withECDSA" : "SHA256withRSA");
        signer.initSign(key);
        signer.update(signed);
        Base64.Encoder base64 = Base64.getEncoder();
        Files.writeString(file.resolveSibling(file.getFileName() + ".update"), "{\"signed\": \"%s\", \"signature\": \"%s\", \"certificate\": \"%s\"}\n"
            .formatted(base64.encodeToString(signed), base64.encodeToString(signer.sign()), base64.encodeToString(certificate.getEncoded())));
        System.out.println(about);
    }
}

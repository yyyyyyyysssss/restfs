import io.restfs.sdk.*;
import java.nio.file.Path;
import java.time.Duration;

public class Upload {
    public static void main(String[] args) throws Exception {
        try (var client = RestFsClient.builder()
                .endpoint(System.getenv("RESTFS_ENDPOINT"))
                .appId(System.getenv("RESTFS_APP_ID"))
                .appSecret(System.getenv("RESTFS_APP_SECRET"))
                .build()) {
            var file = client.upload(Path.of(args[0]), UploadOptions.builder()
                    .onProgress(p -> System.out.printf("%s %.1f%%%n", p.phase(), p.percent()))
                    .build());
            System.out.println(file.id());
            String temporaryLink = client.signedUrl(file.id(), Duration.ofMinutes(5));
            // Return the link to an authorized user. Do not log it.
        }
    }

    // Call only after authorizing the user, target bucket, size and existing session.
    static UploadGrant issue(RestFsClient client, String user, String grantId, String uploadId,
                             UploadMode mode, long approvedBytes) {
        return client.createUploadGrant(GrantOptions.builder()
                .subject(user).bucket("restfs").storageId("LOCAL")
                .mode(mode).maxSize(approvedBytes).grantId(grantId).uploadId(uploadId)
                .expiresIn(Duration.ofMinutes(15)).build());
    }
}

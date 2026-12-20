import io.restfs.sdk.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

public class ClientIT {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[1]);
        try (var client = RestFsClient.builder().endpoint(args[0]).appId(System.getenv("SDK_ID"))
                .appSecret(System.getenv("SDK_SECRET")).partSize(1 << 20).multipartThreshold(2 << 20).build()) {
            byte[] data = new byte[1024 * 1024];
            new Random(4).nextBytes(data);
            long start = System.nanoTime();
            var simple = client.upload(data, "demo.bin", "application/octet-stream");
            System.out.printf("Java simple 1 MiB %.1f ms%n", (System.nanoTime() - start)/1e6);
            check(simple.size() == data.length);
            check(client.getFile(simple.id()).filename().equals("demo.bin"));
            check(client.check(simple.checksum(), simple.size(), "restfs", "LOCAL").found());
            var link = URI.create(client.signedUrl(simple.id(), Duration.ofSeconds(90))).toURL();
            try (var in = link.openStream()) { check(Arrays.equals(in.readAllBytes(), data)); }
            Path dst = root.resolve("download");
            Path temp = dst.resolveSibling("download." + simple.id() + ".part");
            Files.write(temp, Arrays.copyOf(data, 4096));
            Files.writeString(temp.resolveSibling(temp.getFileName() + ".etag"), "\"" + simple.etag() + "\"");
            client.download(simple.id(), dst, new DownloadOptions(true));
            check(Arrays.equals(data, Files.readAllBytes(dst)));
            Path path = root.resolve("source.bin");
            try (var out = Files.newOutputStream(path)) {
                for (int i = 0; i < 12; i++) out.write(data);
                out.write(1);
            }
            start = System.nanoTime();
            var task = client.startUpload(path, UploadOptions.builder().build());
            var file = task.result().get(60, java.util.concurrent.TimeUnit.SECONDS);
            System.out.printf("Java multipart 12 MiB + 1 (13 parts) %.1f ms%n", (System.nanoTime() - start)/1e6);
            client.download(file.id(), dst);
            check(Files.mismatch(path, dst) == -1);
            check(client.resumeUpload(path, UploadOptions.builder().build(), task.checkpoint()).result().get().id().equals(file.id()));
            var times = new ArrayList<Long>();
            for (int i = 0; i < 5; i++) {
                long begin = System.nanoTime();
                var sample = client.upload(data, "sample.bin", "application/octet-stream");
                times.add(System.nanoTime() - begin);
                client.delete(sample.id());
            }
            Collections.sort(times);
            System.out.printf("Java warm 1 MiB median (5 samples): %.1f ms%n", times.get(2)/1e6);
            var grant = client.createUploadGrant(GrantOptions.builder().mode(UploadMode.SIMPLE).subject("user")
                    .bucket("restfs").storageId("LOCAL").maxSize(1024).build());
            Files.writeString(root.resolve("grant"), grant.token());
            client.delete(file.id());
            client.delete(simple.id());
            System.out.println("Java SDK integration passed");
        }
    }
}

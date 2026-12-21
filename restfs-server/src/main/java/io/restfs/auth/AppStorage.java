package io.restfs.auth;

public record AppStorage(String appId, String storageId, String bucketName, String displayName, int sortOrder) {
    AppRegistry.Location location() {
        return new AppRegistry.Location(storageId, bucketName, displayName);
    }
}

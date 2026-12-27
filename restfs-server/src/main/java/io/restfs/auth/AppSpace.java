package io.restfs.auth;

public record AppSpace(String appId, String storageId, String bucketName, String spaceCode) {
    AppRegistry.Location location() {
        return new AppRegistry.Location(storageId, bucketName, spaceCode);
    }
}

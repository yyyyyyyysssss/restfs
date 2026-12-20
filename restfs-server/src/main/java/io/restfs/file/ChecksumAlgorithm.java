package io.restfs.file;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonValue;

public enum ChecksumAlgorithm {
    SHA256("SHA-256");

    @EnumValue
    private final String algorithm;

    ChecksumAlgorithm(String algorithm) {
        this.algorithm = algorithm;
    }

    @JsonValue
    public String algorithm() {
        return algorithm;
    }
}

package com.netops.platform.core.security;

/**
 * 凭据加解密失败。异常消息只描述类别，不包含明文、密文或密钥内容。
 */
public class SecretException extends RuntimeException {

    public SecretException(String message) {
        super(message);
    }

    public SecretException(String message, Throwable cause) {
        super(message, cause);
    }
}

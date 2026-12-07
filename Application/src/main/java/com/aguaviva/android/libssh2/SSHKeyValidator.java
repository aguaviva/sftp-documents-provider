package com.aguaviva.android.libssh2;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;

final class SSHKeyValidator {
    private static final String PRIVATE_KEY_BEGIN = "-----BEGIN RSA PRIVATE KEY-----";
    private static final String PRIVATE_KEY_END = "-----END RSA PRIVATE KEY-----";
    private static final byte[] RSA_ALGORITHM_IDENTIFIER = {
            0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
            (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00
    };

    private SSHKeyValidator() {
    }

    static void validate(String privateKey) throws IOException {
        parsePrivateKey(privateKey);
    }

    static String deriveOpenSshPublicKey(String privateKey) throws IOException {
        RSAPrivateCrtKey key = parsePrivateKey(privateKey);
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        writeSshField(blob, "ssh-rsa".getBytes(StandardCharsets.US_ASCII));
        writeSshField(blob, key.getPublicExponent().toByteArray());
        writeSshField(blob, key.getModulus().toByteArray());
        return "ssh-rsa " + Base64.encodeToString(blob.toByteArray(), Base64.NO_WRAP);
    }

    private static void writeSshField(ByteArrayOutputStream output, byte[] value)
            throws IOException {
        int length = value.length;
        output.write((length >>> 24) & 0xff);
        output.write((length >>> 16) & 0xff);
        output.write((length >>> 8) & 0xff);
        output.write(length & 0xff);
        output.write(value);
    }

    private static RSAPrivateCrtKey parsePrivateKey(String privateKey) throws IOException {
        if (privateKey == null) {
            throw new IOException("Enter an unencrypted RSA private key.");
        }

        String pem = privateKey.trim();
        if (!pem.startsWith(PRIVATE_KEY_BEGIN) || !pem.endsWith(PRIVATE_KEY_END)) {
            throw new IOException("Private key must be an unencrypted RSA PEM key "
                    + "beginning with " + PRIVATE_KEY_BEGIN + ".");
        }

        String encoded = pem.substring(
                PRIVATE_KEY_BEGIN.length(), pem.length() - PRIVATE_KEY_END.length()
        ).replaceAll("\\s", "");
        if (encoded.isEmpty() || encoded.length() % 4 != 0
                || !encoded.matches("[A-Za-z0-9+/]+={0,2}")) {
            throw new IOException("Private key PEM data is malformed.");
        }

        try {
            byte[] pkcs1 = Base64.decode(encoded, Base64.DEFAULT);
            byte[] pkcs8 = wrapPkcs1Key(pkcs1);
            java.security.PrivateKey key = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            if (!(key instanceof RSAPrivateCrtKey)) {
                throw new IOException("Private key is not a valid RSA key.");
            }
            return (RSAPrivateCrtKey) key;
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new IOException("Private key is invalid or encrypted. "
                    + "Check the PEM contents and remove its passphrase.", e);
        }
    }

    private static byte[] wrapPkcs1Key(byte[] pkcs1) throws IOException {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.write(new byte[]{0x02, 0x01, 0x00});
        content.write(RSA_ALGORITHM_IDENTIFIER);
        content.write(0x04);
        writeDerLength(content, pkcs1.length);
        content.write(pkcs1);

        byte[] encodedContent = content.toByteArray();
        ByteArrayOutputStream sequence = new ByteArrayOutputStream();
        sequence.write(0x30);
        writeDerLength(sequence, encodedContent.length);
        sequence.write(encodedContent);
        return sequence.toByteArray();
    }

    private static void writeDerLength(ByteArrayOutputStream output, int length) {
        if (length < 0x80) {
            output.write(length);
            return;
        }

        int byteCount = 0;
        for (int value = length; value != 0; value >>>= 8) {
            byteCount++;
        }
        output.write(0x80 | byteCount);
        for (int shift = (byteCount - 1) * 8; shift >= 0; shift -= 8) {
            output.write((length >>> shift) & 0xff);
        }
    }

}

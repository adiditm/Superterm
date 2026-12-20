package com.superterm.tunnel;

import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class VaultDecryptor {

    // Matches Rust argon2 0.5 Argon2::default() parameters:
    // Argon2id v0x13, m=19456 KiB, t=2 iterations, p=1 lane, 32-byte key.
    private static final int ARGON2_MEMORY_KB = 19456;
    private static final int ARGON2_ITERATIONS = 2;
    private static final int ARGON2_PARALLELISM = 1;
    private static final int KEY_LEN = 32;

    public static String decryptStvault(byte[] data, String masterPassword) throws Exception {
        if (data == null || data.length < 32) {
            throw new IllegalArgumentException("Invalid .stvault file (too short).");
        }
        if (data[0] != 'S' || data[1] != 'T' || data[2] != 'V' || data[3] != '1') {
            throw new IllegalArgumentException("Invalid .stvault magic header (expected STV1).");
        }
        if (masterPassword == null || masterPassword.isEmpty()) {
            throw new IllegalArgumentException("Master password cannot be empty.");
        }

        byte[] salt = Arrays.copyOfRange(data, 4, 20);
        byte[] nonce = Arrays.copyOfRange(data, 20, 32);
        byte[] ciphertext = Arrays.copyOfRange(data, 32, data.length);

        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(ARGON2_MEMORY_KB)
                .withIterations(ARGON2_ITERATIONS)
                .withParallelism(ARGON2_PARALLELISM)
                .withSalt(salt)
                .build();

        Argon2BytesGenerator gen = new Argon2BytesGenerator();
        gen.init(params);
        byte[] key = new byte[KEY_LEN];
        gen.generateBytes(masterPassword.getBytes(StandardCharsets.UTF_8), key);

        GCMBlockCipher cipher = new GCMBlockCipher(AESEngine.newInstance());
        cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce));

        byte[] plaintext = new byte[cipher.getOutputSize(ciphertext.length)];
        int len = cipher.processBytes(ciphertext, 0, ciphertext.length, plaintext, 0);
        len += cipher.doFinal(plaintext, len);

        return new String(plaintext, 0, len, StandardCharsets.UTF_8);
    }

    public static List<TunnelModels.HostProfile> parseProfiles(String vaultJson) throws Exception {
        JSONObject root = new JSONObject(vaultJson);
        JSONArray arr = root.optJSONArray("profiles");
        List<TunnelModels.HostProfile> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null) {
                    list.add(TunnelModels.HostProfile.fromJson(obj));
                }
            }
        }
        return list;
    }

    public static List<TunnelModels.SqlConfig> parseSqlConnections(String vaultJson) throws Exception {
        JSONObject root = new JSONObject(vaultJson);
        JSONArray arr = root.optJSONArray("sql_connections");
        List<TunnelModels.SqlConfig> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null) {
                    list.add(TunnelModels.SqlConfig.fromJson(obj));
                }
            }
        }
        return list;
    }
}

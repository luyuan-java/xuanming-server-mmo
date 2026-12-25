package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** {@code docker save} 出来的归档。只读 manifest.json 和它指到的镜像配置，按文件头跳着找，不解包。 */
final class ImageArchive {

    /**
     * @param imageId 镜像配置的摘要。仓库里的镜像清单也引用它，所以推送之后还能核对是不是同一个镜像
     * @param config  标签、运行用户等
     */
    record Image(String imageId, JsonNode config) {
    }

    private static final int BLOCK = 512;

    private ImageArchive() {
    }

    /** ref → 镜像。 */
    static Map<String, Image> read(Path tar) {
        Map<String, Image> images = new HashMap<>();
        try (RandomAccessFile file = new RandomAccessFile(tar.toFile(), "r")) {
            Map<String, long[]> index = index(file);
            for (JsonNode image : Kube.JSON.readTree(content(file, index, "manifest.json"))) {
                byte[] config = content(file, index, image.path("Config").asText());
                Image found = new Image("sha256:" + sha256(config), Kube.JSON.readTree(config).path("config"));
                image.path("RepoTags").forEach(ref -> images.put(ref.asText(), found));
            }
        } catch (IOException | NumberFormatException e) {
            throw OpsFailure.failed(tar + " is not a readable docker archive: " + e);
        }
        return images;
    }

    /** 文件名 → {位置, 长度}。 */
    private static Map<String, long[]> index(RandomAccessFile file) throws IOException {
        Map<String, long[]> index = new HashMap<>();
        byte[] header = new byte[BLOCK];
        long position = 0;
        while (position + BLOCK <= file.length()) {
            file.seek(position);
            file.readFully(header);
            String name = field(header, 0, 100);
            if (name.isEmpty()) {
                break; // 全零块 = 归档结尾
            }
            long size = Long.parseLong(field(header, 124, 12).strip(), 8);
            index.put(name, new long[] {position + BLOCK, size});
            position += BLOCK + (size + BLOCK - 1) / BLOCK * BLOCK;
        }
        return index;
    }

    private static String field(byte[] header, int offset, int length) {
        String text = new String(header, offset, length, StandardCharsets.US_ASCII);
        int end = text.indexOf('\0');
        return end < 0 ? text : text.substring(0, end);
    }

    private static byte[] content(RandomAccessFile file, Map<String, long[]> index, String name) throws IOException {
        long[] at = index.get(name);
        if (at == null) {
            throw new IOException("no entry " + name);
        }
        byte[] content = new byte[Math.toIntExact(at[1])];
        file.seek(at[0]);
        file.readFully(content);
        return content;
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

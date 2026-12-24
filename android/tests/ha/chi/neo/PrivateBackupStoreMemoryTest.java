package ha.chi.neo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;

/** 64 MiB 文件放进 32 MiB 堆跑：确保逐块流式加解密不把整文件攒进内存。 */
public final class PrivateBackupStoreMemoryTest {
    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("hachineo-backup-memory-").toFile();
        try {
            File source = new File(tmp, "source"), restored = new File(tmp, "restored"), archive = new File(tmp, "archive.hnbak");
            File large = new File(source, "files/home/large.bin");
            if (!large.getParentFile().mkdirs()) throw new AssertionError("建不了测试目录");
            byte[] buf = new byte[1 << 20];
            try (FileOutputStream out = new FileOutputStream(large)) {
                for (int i = 0; i < 64; i++) { Arrays.fill(buf, (byte) i); out.write(buf); }
                out.getFD().sync();
            }
            char[] pass = "memory-test-only-password".toCharArray();
            PrivateBackupStore.Metadata meta = new PrivateBackupStore.Metadata("ha.chi.neo", "0.3.3-test", "arm64-v8a", 1);
            try (FileOutputStream out = new FileOutputStream(archive)) {
                PrivateBackupStore.exportTree(source, out, pass, meta, null);
                out.getFD().sync();
            }
            PrivateBackupStore.Work work;
            try (FileInputStream in = new FileInputStream(archive)) {
                work = PrivateBackupStore.stage(in, restored, pass, "ha.chi.neo", "arm64-v8a", null);
            }
            File copy = new File(work.payload, "files/home/large.bin");
            if (copy.length() != 64L << 20) throw new AssertionError("恢复大小不符");
            try (RandomAccessFile r = new RandomAccessFile(copy, "r")) {
                r.seek((63L << 20) + 17);
                if (r.readUnsignedByte() != 63) throw new AssertionError("末块内容不符");
            }
            // 对抗回归（E5）：32 MiB 堆下，140 字节恶意包伪造 64 MiB 清单长度必须在密码校验阶段拒绝，绝不预分配引发 OOM。
            java.io.ByteArrayOutputStream evil = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream dout = new java.io.DataOutputStream(evil);
            dout.write(PrivateBackupCrypto.MAGIC);
            dout.writeInt(PrivateBackupCrypto.VERSION);
            dout.writeInt(PrivateBackupCrypto.KDF_ITERS);
            dout.write(new byte[16]);
            PrivateBackupCrypto.writeString(dout, "ha.chi.neo", 256);
            PrivateBackupCrypto.writeString(dout, "0.3.3-test", 256);
            PrivateBackupCrypto.writeString(dout, "arm64-v8a", 64);
            dout.writeLong(1L);
            dout.write(new byte[12]);
            PrivateBackupCrypto.writeBytes(dout, new byte[48], 128);
            dout.write(new byte[12]);
            dout.writeInt(64 << 20); // 声明 64 MiB 清单但无后续字节
            dout.flush();
            boolean rejectedNoOom = false;
            try {
                PrivateBackupStore.stage(new java.io.ByteArrayInputStream(evil.toByteArray()), restored, pass, "ha.chi.neo", "arm64-v8a", null);
            } catch (java.io.IOException expected) {
                rejectedNoOom = true;
            }
            if (!rejectedNoOom) throw new AssertionError("伪造 64 MiB 清单头未被正常 IOException 拒绝");

            Arrays.fill(pass, '\0'); Arrays.fill(buf, (byte) 0);
            System.out.println("✓ PrivateBackupStoreMemoryTest：32 MiB 堆完成 64 MiB 分块导出/恢复与预认证 OOM 防护");
        } finally {
            PrivateBackupStore.deleteTree(tmp);
        }
    }
}

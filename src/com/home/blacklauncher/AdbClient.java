package com.home.blacklauncher;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

/**
 * Минимальный клиент ADB: телевизор подключается к собственному доступу разработчика
 * (127.0.0.1:5555 при включённой «Отладке по USB») — так лаунчер настраивает телевизор без компьютера.
 * При первом подключении телевизор спрашивает «Разрешить отладку?» — это решение владельца.
 */
final class AdbClient implements Closeable {

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_VERSION = 0x01000000;
    private static final int MAX_DATA = 256 * 1024;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;

    /** PKCS#1 v1.5 (тип 1) для 2048-битного ключа + DigestInfo SHA-1: так adb подписывает 20-байтовый токен. */
    private static final byte[] SHA1_DIGEST_INFO = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private int nextLocalId = 1;

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private AdbClient(Socket socket) throws IOException {
        this.socket = socket;
        in = new DataInputStream(socket.getInputStream());
        out = socket.getOutputStream();
    }

    /**
     * Подключиться и пройти проверку ключа. Если ключ ещё не разрешён, телевизор покажет
     * «Разрешить отладку?» — ждём ответа до waitForUserMs.
     */
    static AdbClient connect(Context c, String host, int port, int waitForUserMs) throws Exception {
        KeyPair keys = loadOrCreateKeys(c);
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 3000);
        s.setSoTimeout(waitForUserMs);
        AdbClient adb = new AdbClient(s);
        try {
            adb.send(A_CNXN, A_VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.UTF_8));
            boolean signed = false, keySent = false;
            while (true) {
                Msg m = adb.read();
                if (m.cmd == A_CNXN) {
                    s.setSoTimeout(30000);
                    return adb;
                }
                if (m.cmd != A_AUTH || m.arg0 != AUTH_TOKEN) continue;
                if (!signed) {
                    adb.send(A_AUTH, AUTH_SIGNATURE, 0, sign(keys.getPrivate(), m.data));
                    signed = true;
                } else if (!keySent) {
                    // Ключ телевизору незнаком — отправляем открытый ключ, он спросит владельца
                    adb.send(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload((RSAPublicKey) keys.getPublic()));
                    keySent = true;
                } else {
                    throw new SecurityException("Отладка не разрешена");
                }
            }
        } catch (Exception e) {
            adb.close();
            throw e;
        }
    }

    /** Выполнить команду оболочки и вернуть её вывод. */
    String shell(String command) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        int remote = 0;
        while (true) {
            Msg m = read();
            if (m.arg1 != local) continue;
            if (m.cmd == A_OKAY) {
                remote = m.arg0;
            } else if (m.cmd == A_WRTE) {
                remote = m.arg0;
                result.write(m.data);
                send(A_OKAY, local, remote, new byte[0]);
            } else if (m.cmd == A_CLSE) {
                send(A_CLSE, local, m.arg0, new byte[0]);
                break;
            }
        }
        return new String(result.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Сколько ждать ответа команды: установка программ молчит до самого конца. */
    void setTimeout(int ms) throws IOException {
        socket.setSoTimeout(ms);
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd);
        out.write(h.array());
        out.write(data);
        out.flush();
    }

    private Msg read() throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int len = h.getInt();
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    // ---------- Ключи ----------

    private static KeyPair loadOrCreateKeys(Context c) throws Exception {
        File priv = new File(c.getFilesDir(), "adbkey"), pub = new File(c.getFilesDir(), "adbkey.pub");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (priv.exists() && pub.exists()) {
            PrivateKey p = kf.generatePrivate(new PKCS8EncodedKeySpec(readAll(priv)));
            PublicKey q = kf.generatePublic(new X509EncodedKeySpec(readAll(pub)));
            return new KeyPair(q, p);
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        writeAll(priv, kp.getPrivate().getEncoded());
        writeAll(pub, kp.getPublic().getEncoded());
        return kp;
    }

    private static byte[] sign(PrivateKey key, byte[] token) throws Exception {
        byte[] block = new byte[256];
        int padEnd = block.length - SHA1_DIGEST_INFO.length - token.length - 1;
        block[0] = 0x00;
        block[1] = 0x01;
        for (int i = 2; i < padEnd; i++) block[i] = (byte) 0xff;
        block[padEnd] = 0x00;
        System.arraycopy(SHA1_DIGEST_INFO, 0, block, padEnd + 1, SHA1_DIGEST_INFO.length);
        System.arraycopy(token, 0, block, padEnd + 1 + SHA1_DIGEST_INFO.length, token.length);
        Cipher rsa = Cipher.getInstance("RSA/ECB/NoPadding");
        rsa.init(Cipher.ENCRYPT_MODE, key);
        return rsa.doFinal(block);
    }

    /** Открытый ключ в формате adb (как в ~/.android/adbkey.pub). */
    private static byte[] publicKeyPayload(RSAPublicKey key) {
        BigInteger r32 = BigInteger.ZERO.setBit(32);
        BigInteger n = key.getModulus();
        BigInteger rr = BigInteger.ZERO.setBit(2048).modPow(BigInteger.valueOf(2), n);
        BigInteger n0inv = n.remainder(r32).modInverse(r32);
        ByteBuffer b = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(64);
        b.putInt(n0inv.negate().intValue());
        int[] words = new int[64];
        BigInteger x = n;
        for (int i = 0; i < 64; i++) {
            BigInteger[] qr = x.divideAndRemainder(r32);
            x = qr[0];
            words[i] = qr[1].intValue();
        }
        for (int w : words) b.putInt(w);
        x = rr;
        for (int i = 0; i < 64; i++) {
            BigInteger[] qr = x.divideAndRemainder(r32);
            x = qr[0];
            words[i] = qr[1].intValue();
        }
        for (int w : words) b.putInt(w);
        b.putInt(key.getPublicExponent().intValue());
        String text = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " Domashniy-ekran@tv\0";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] data = new byte[(int) f.length()];
        try (DataInputStream d = new DataInputStream(new FileInputStream(f))) {
            d.readFully(data);
        }
        return data;
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(data);
        }
    }
}

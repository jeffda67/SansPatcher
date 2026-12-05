package com.sans.patchloader;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Patcher engine: takes any Unity APK + any .so and produces a patched,
 * re-signed APK that loads the .so at launch — the LibLoader method.
 *
 * Steps:
 * 1. Read the APK zip at the raw level (untouched entries stay byte-identical).
 * 2. Find the dex containing UnityPlayerActivity; patch it with DexPatch.
 *    No such dex anywhere → "not a Unity game", clean refusal.
 * 3. Replace that dex entry (same compression method as the original).
 * 4. Add the .so as lib/arm64-v8a/&lt;filename&gt;.so, STORED, 16 KB-aligned.
 * 5. Drop META-INF/* (signing regenerates it).
 * 6. Write the unsigned aligned APK, then sign it with apksig (V1+V2+V3)
 *    using the caller's key.
 *
 * Nothing about the original package name or versionCode is changed, so
 * the patched APK authenticates and plays multiplayer exactly like the
 * original (Gorilla Soccer never validates the signing cert; entitlement
 * is by app ID — see ANTI_CHEAT_HUNT.md). No auth bypass exists in this
 * engine, because none is needed.
 *
 * Pure Java + dexlib2 + apksig. No Android APIs, so this class runs on a
 * plain JVM — that is how it is verified on the VM (see PatchMain).
 */
public final class PatchEngine {

    /** Default minSdk used for apksig (all Quest Unity games are 29+). */
    public static final int DEFAULT_MIN_SDK = 29;

    private PatchEngine() {
    }

    public static final class PatchException extends Exception {
        public PatchException(String message) {
            super(message);
        }

        public PatchException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class Result {
        public File outputApk;
        public String libName;
        public String patchedDexName;
        public long inputSize;
        public long outputSize;
        public String outputMd5;
        public String outputSha256;
    }

    /**
     * Patches {@code inputApk} with {@code soFile} and writes the signed
     * output APK to {@code outputApk}. {@code workDir} must exist; temp
     * files are cleaned up.
     */
    public static Result patch(File inputApk, File soFile, File outputApk,
            File workDir, PrivateKey signingKey, List<X509Certificate> certs,
            int minSdk) throws PatchException {
        String soFileName = soFile.getName();
        String libName = libNameFromFileName(soFileName);
        try {
            byte[] soBytes = Files.readAllBytes(soFile.toPath());
            List<ZipIO.EntryMeta> metas = ZipIO.readIndex(inputApk);

            // 1. Find + patch the dex with UnityPlayerActivity.
            String patchedDexName = null;
            byte[] patchedDex = null;
            for (ZipIO.EntryMeta m : metas) {
                if (!isDexName(m.name)) continue;
                byte[] raw = rawDexBytes(inputApk, m);
                if (DexPatch.containsTarget(raw)) {
                    patchedDex = DexPatch.patch(raw, libName);
                    patchedDexName = m.name;
                    break;
                }
            }
            if (patchedDex == null) {
                throw new PatchException(
                        "not a Unity game — no UnityPlayerActivity found in any dex");
            }

            // 2. Stream the APK back out: untouched entries copied verbatim,
            // the patched dex swapped in, the .so added, META-INF/* dropped.
            File unsignedApk = new File(workDir, "unsigned.apk");
            try (ZipIO.Writer writer = new ZipIO.Writer(unsignedApk)) {
                for (ZipIO.EntryMeta m : metas) {
                    if (m.name.startsWith("META-INF/")) continue; // signing regenerates
                    if (m.name.equals(patchedDexName)) {
                        byte[] data;
                        long crc = ZipIO.crcOf(patchedDex);
                        if (m.method == ZipIO.METHOD_STORED) {
                            data = patchedDex;
                        } else {
                            data = ZipIO.deflate(patchedDex);
                        }
                        writer.addEntry(m.name, m.method, crc, patchedDex.length,
                                m.dosTime, m.dosDate, m.versionMadeBy, m.externalAttrs,
                                ZipIO.ALIGN_DEFAULT,
                                new java.io.ByteArrayInputStream(data), data.length);
                        continue;
                    }
                    if ((m.flags & 0x08) != 0) {
                        // Data descriptor: sizes are not in the headers, so the
                        // entry must be decompressed and recompressed. v1.0 did
                        // this with two whole-entry byte[]s in RAM — on a 1 GB
                        // APK that OOM-crashes the app mid-patch (libil2cpp.so
                        // alone is 115 MB). v1.1 streams it through a temp file
                        // instead: deflate to disk once, then stream the temp
                        // file into the writer. No whole-entry buffer anywhere.
                        File tmp = new File(workDir, "dd-" + m.name.hashCode() + ".tmp");
                        long[] info = ZipIO.deflateEntryToFile(inputApk, m, tmp);
                        try (java.io.InputStream in = new java.io.FileInputStream(tmp)) {
                            writer.addEntry(m.name, ZipIO.METHOD_DEFLATED, info[0],
                                    info[1], m.dosTime, m.dosDate, m.versionMadeBy,
                                    m.externalAttrs, ZipIO.ALIGN_DEFAULT, in, info[2]);
                        } finally {
                            tmp.delete();
                        }
                        continue;
                    }
                    try (java.io.InputStream in = ZipIO.openEntryData(inputApk, m)) {
                        writer.addEntry(m.name, m.method, m.crc, m.uncompressedSize,
                                m.dosTime, m.dosDate, m.versionMadeBy, m.externalAttrs,
                                ZipIO.ALIGN_DEFAULT, in, m.compressedSize);
                    }
                }
                // 3. Add the .so, STORED, 16 KB-aligned.
                writer.addEntry("lib/arm64-v8a/" + soFileName, ZipIO.METHOD_STORED,
                        ZipIO.crcOf(soBytes), soBytes.length, 0, 0x21, 20, 0,
                        ZipIO.ALIGN_SO,
                        new java.io.ByteArrayInputStream(soBytes), soBytes.length);
                writer.finish();
            }

            // 4. Sign.
            sign(unsignedApk, outputApk, signingKey, certs, minSdk);
            unsignedApk.delete();

            Result r = new Result();
            r.outputApk = outputApk;
            r.libName = libName;
            r.patchedDexName = patchedDexName;
            r.inputSize = inputApk.length();
            r.outputSize = outputApk.length();
            r.outputMd5 = md5(outputApk);
            r.outputSha256 = sha256(outputApk);
            return r;
        } catch (PatchException e) {
            throw e;
        } catch (Exception e) {
            throw new PatchException("patch failed: " + e.getMessage(), e);
        }
    }

    /** Library name for System.loadLibrary: strip "lib" prefix and ".so" suffix. */
    public static String libNameFromFileName(String fileName) throws PatchException {
        String name = fileName;
        if (name.startsWith("lib")) name = name.substring(3);
        if (name.endsWith(".so")) name = name.substring(0, name.length() - 3);
        if (name.isEmpty() || !name.matches("[A-Za-z0-9_]+")) {
            throw new PatchException("bad .so filename (need lib<name>.so): " + fileName);
        }
        return name;
    }

    /** Same as libNameFromFileName, but returns null instead of throwing. */
    public static String libNameFromFileNameOrNull(String fileName) {
        try {
            return libNameFromFileName(fileName);
        } catch (PatchException e) {
            return null;
        }
    }

    private static boolean isDexName(String name) {
        return name.equals("classes.dex") || name.matches("classes\\d+\\.dex");
    }

    /** Raw (uncompressed) bytes of a dex entry. */
    private static byte[] rawDexBytes(File apk, ZipIO.EntryMeta m) throws Exception {
        if ((m.flags & 0x08) != 0) {
            // Data descriptor: readEntryData already returns decompressed bytes.
            return ZipIO.readEntryData(apk, m);
        }
        byte[] stored = ZipIO.readEntryData(apk, m);
        if (m.method == ZipIO.METHOD_STORED) return stored;
        // ZIP DEFLATED entries are raw deflate — Inflater must be nowrap.
        try (java.util.zip.InflaterInputStream in =
                     new java.util.zip.InflaterInputStream(
                             new java.io.ByteArrayInputStream(stored),
                             new java.util.zip.Inflater(true))) {
            return in.readAllBytes();
        }
    }

    private static void sign(File inputApk, File outputApk, PrivateKey key,
            List<X509Certificate> certs, int minSdk) throws Exception {
        ApkSigner.SignerConfig config =
                new ApkSigner.SignerConfig.Builder("patcher", key, certs).build();
        new ApkSigner.Builder(Collections.singletonList(config))
                .setInputApk(inputApk)
                .setOutputApk(outputApk)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setMinSdkVersion(minSdk)
                .build()
                .sign();
    }

    private static String md5(File f) throws Exception {
        return hex(digestFile(f, "MD5"));
    }

    private static String sha256(File f) throws Exception {
        return hex(digestFile(f, "SHA-256"));
    }

    /**
     * Streaming file digest. v1.0 used Files.readAllBytes() here — that
     * loads the whole ~1 GB output APK into RAM twice (md5, then sha256)
     * and OOM-crashes the app right after patching finishes, which is
     * exactly the v1.0 crash: patch + sign complete, then dead.
     */
    private static byte[] digestFile(File f, String algorithm) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance(algorithm);
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
        }
        return md.digest();
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ---------- JVM entry point (VM verification, not used by the app) ----------

    /**
     * Usage: PatchEngine &lt;inputApk&gt; &lt;soFile&gt; &lt;outputApk&gt;
     * &lt;keystore&gt; &lt;storePass&gt; &lt;alias&gt; &lt;keyPass&gt; [workDir]
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 7) {
            System.err.println("usage: PatchEngine <inputApk> <soFile> <outputApk> "
                    + "<keystore> <storePass> <alias> <keyPass> [workDir]");
            System.exit(2);
        }
        File inputApk = new File(args[0]);
        File soFile = new File(args[1]);
        File outputApk = new File(args[2]);
        File workDir = args.length > 7 ? new File(args[7]) : new File(".");
        workDir.mkdirs();

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, args[4].toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey(args[5], args[6].toCharArray());
        Certificate[] chain = ks.getCertificateChain(args[5]);
        List<X509Certificate> certs = new ArrayList<>();
        for (Certificate c : chain) certs.add((X509Certificate) c);

        System.out.println("== Sans Patcher engine ==");
        System.out.println("input:  " + inputApk + " (" + inputApk.length() + " bytes)");
        System.out.println("payload: " + soFile + " (" + soFile.length() + " bytes)");
        Result r = patch(inputApk, soFile, outputApk, workDir, key, certs, DEFAULT_MIN_SDK);
        System.out.println("patched dex: " + r.patchedDexName);
        System.out.println("lib name: " + r.libName);
        System.out.println("output: " + r.outputApk + " (" + r.outputSize + " bytes)");
        System.out.println("md5:    " + r.outputMd5);
        System.out.println("sha256: " + r.outputSha256);
        System.out.println("PATCH OK");
    }
}

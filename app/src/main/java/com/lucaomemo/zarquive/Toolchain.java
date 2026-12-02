package com.lucaomemo.zarquive;

import android.content.Context;
import com.android.apksig.ApkSigner;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.json.JSONObject;

/** Compilador no aparelho: Java (ECJ) -> JAR, ou Java -> classes.dex (D8) -> APK assinado (apksig). */
final class Toolchain {
    interface Out { void log(String s, boolean err); void progress(String label, int pct); }

    private final Context ctx;
    private final Out out;
    private final List<File> javaFiles = new ArrayList<>();
    private PrivateKey key;
    private X509Certificate cert;

    Toolchain(Context ctx, Out out) { this.ctx = ctx; this.out = out; }

    File run(JSONObject o, byte[] zip) throws Exception {
        String type = o.optString("type", "auto");
        String name = o.optString("name", "app").replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty()) name = "app";
        File work = new File(ctx.getCacheDir(), "work");
        deleteTree(work);
        File src = new File(work, "src");
        src.mkdirs();
        out.progress("Extraindo projeto", 5);
        unzip(zip, src);
        File[] top = src.listFiles();
        if (top != null && top.length == 1 && top[0].isDirectory()) src = top[0];
        collect(src, ".java", javaFiles);
        out.log("Projeto: " + javaFiles.size() + " arquivo(s) .java", false);
        if (javaFiles.isEmpty()) throw new IllegalStateException("Nenhum arquivo .java encontrado. Esta etapa compila só Java (sem Kotlin).");
        if (type.equals("auto")) type = (new File(src, "AndroidManifest.xml").isFile() || !detectActivity().isEmpty()) ? "apk" : "jar";
        if (type.equals("apk") && !new File(src, "AndroidManifest.xml").isFile() && detectActivity().isEmpty()) {
            out.log("AVISO: não achei uma Activity nem AndroidManifest.xml. Gerando JAR no lugar de APK.", false);
            type = "jar";
        }
        out.log("Tipo: " + type, false);
        File androidJar = ensureAndroidJar();
        File classes = new File(work, "classes");
        classes.mkdirs();
        compile(src, androidJar, classes);
        File result = type.equals("apk") ? makeApk(src, work, classes, androidJar, name, o) : makeJar(src, classes, name, o.optString("main", ""));
        out.progress("Pronto", 100);
        out.log("OK: " + result.getName() + " (" + result.length() + " bytes)", false);
        return result;
    }

    private File lambdaStubs() throws IOException {
        File f = new File(ctx.getFilesDir(), "lambda-stubs.jar");
        if (!f.isFile() || f.length() < 1000) {
            try (InputStream in = ctx.getAssets().open("lambda-stubs.jar"); FileOutputStream o = new FileOutputStream(f)) { copy(in, o); }
        }
        return f;
    }

    private File ensureAndroidJar() throws IOException {
        File f = new File(ctx.getFilesDir(), "android.jar");
        if (!f.isFile() || f.length() < 1000000) {
            out.log("Preparando android.jar (só na primeira vez)", false);
            try (InputStream in = ctx.getAssets().open("android.jar"); FileOutputStream o = new FileOutputStream(f)) { copy(in, o); }
        }
        return f;
    }

    private void compile(File src, File androidJar, File classes) throws Exception {
        out.progress("Compilando Java (ECJ)", 20);
        List<String> a = new ArrayList<>(Arrays.asList("-1.8", "-proc:none", "-nowarn", "-encoding", "UTF-8",
            "-bootclasspath", androidJar.getPath(), "-d", classes.getPath()));
        StringBuilder cp = new StringBuilder();
        List<File> libs = new ArrayList<>();
        collect(new File(src, "libs"), ".jar", libs);
        for (File l : libs) cp.append(l.getPath()).append(File.pathSeparator);
        cp.append(lambdaStubs().getPath()).append(File.pathSeparator);
        if (cp.length() > 0) { a.add("-classpath"); a.add(cp.toString()); }
        for (File f : javaFiles) a.add(f.getPath());
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        out.log("ECJ: compilando " + javaFiles.size() + " arquivo(s)", false);
        boolean ok = new org.eclipse.jdt.internal.compiler.batch.Main(pw, pw, false, null, null).compile(a.toArray(new String[0]));
        pw.flush();
        for (String l : sw.toString().split("\n")) if (!l.trim().isEmpty()) out.log(l, !ok);
        if (!ok) throw new IllegalStateException("Erros de compilação Java (veja o console acima)");
        out.log("OK: Java compilado", false);
    }

    private File makeJar(File src, File classes, String name, String main) throws Exception {
        out.progress("Gerando JAR", 85);
        if (main.isEmpty()) main = detectMain();
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().putValue("Created-By", "ZArquive");
        if (!main.isEmpty()) mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, main);
        out.log(main.isEmpty() ? "Sem Main-Class (biblioteca ou plugin)" : "Main-Class: " + main, false);
        File outFile = outFile(name + ".jar");
        Set<String> seen = new HashSet<>();
        try (JarOutputStream jo = new JarOutputStream(new FileOutputStream(outFile), mf)) {
            addTree(jo, classes, classes, seen);
            for (String r : new String[]{"src/main/resources", "resources"}) {
                File d = new File(src, r);
                if (d.isDirectory()) addTree(jo, d, d, seen);
            }
            for (String f : new String[]{"plugin.yml", "paper-plugin.yml", "bungee.yml", "config.yml"}) {
                File x = new File(src, f);
                if (x.isFile() && seen.add(f)) put(jo, f, bytes(x));
            }
        }
        return outFile;
    }

    private File makeApk(File src, File work, File classes, File androidJar, String name, JSONObject o) throws Exception {
        int minSdk = o.optInt("minSdk", 24);
        out.progress("Gerando classes.dex (D8)", 50);
        File dex = new File(work, "dex");
        dex.mkdirs();
        List<File> cls = new ArrayList<>();
        collect(classes, ".class", cls);
        List<File> libs = new ArrayList<>();
        collect(new File(src, "libs"), ".jar", libs);
        List<Path> ps = new ArrayList<>();
        for (File f : cls) ps.add(f.toPath());
        for (File f : libs) ps.add(f.toPath());
        out.log("D8: " + cls.size() + " classe(s) -> classes.dex", false);
        D8Command.Builder db = D8Command.builder(new DiagnosticsHandler() {
            @Override public void error(Diagnostic d) { out.log("D8 erro: " + d.getDiagnosticMessage(), true); }
            @Override public void warning(Diagnostic d) { out.log("D8 aviso: " + d.getDiagnosticMessage(), false); }
            @Override public void info(Diagnostic d) { }
        });
        db.setMinApiLevel(minSdk).addLibraryFiles(androidJar.toPath()).addProgramFiles(ps).setOutput(dex.toPath(), OutputMode.DexIndexed);
        D8.run(db.build());
        out.log("OK: classes.dex gerado", false);

        out.progress("Montando manifesto", 65);
        File mfFile = new File(src, "AndroidManifest.xml");
        String xml;
        if (mfFile.isFile()) {
            xml = new String(bytes(mfFile), StandardCharsets.UTF_8);
        } else {
            String act = detectActivity();
            if (act.isEmpty()) throw new IllegalStateException("Não achei uma Activity (class X extends Activity) nem um AndroidManifest.xml");
            String pkg = o.optString("package", "");
            if (pkg.isEmpty()) pkg = act.contains(".") ? act.substring(0, act.lastIndexOf('.')) : "com.zarquive.app";
            xml = defaultManifest(pkg, name, act, minSdk);
            out.log("AndroidManifest.xml gerado: pacote " + pkg + ", Activity " + act, false);
        }
        List<String> warns = new ArrayList<>();
        byte[] axml = Axml.encode(xml, warns);
        for (String w : warns) out.log(w, false);

        out.progress("Montando APK", 75);
        File unsigned = new File(work, "unsigned.apk");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(unsigned))) {
            put(z, "AndroidManifest.xml", axml);
            File[] ds = dex.listFiles();
            if (ds != null) for (File d : ds) if (d.getName().endsWith(".dex")) put(z, d.getName(), bytes(d));
            File assets = new File(src, "assets");
            if (assets.isDirectory()) addTree(z, assets, src, new HashSet<String>());
        }

        out.progress("Assinando APK", 85);
        loadKey();
        File outFile = outFile(name + ".apk");
        ApkSigner.SignerConfig sc = new ApkSigner.SignerConfig.Builder("zarquive", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(sc)).setInputApk(unsigned).setOutputApk(outFile)
            .setMinSdkVersion(minSdk).setV1SigningEnabled(true).setV2SigningEnabled(true).build().sign();
        out.log("OK: APK assinado (chave do ZArquive)", false);
        return outFile;
    }

    private void loadKey() throws Exception {
        File kf = new File(ctx.getFilesDir(), "zq.key"), cf = new File(ctx.getFilesDir(), "zq.crt");
        if (kf.isFile() && cf.isFile()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(bytes(kf)));
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(bytes(cf)));
            return;
        }
        out.log("Gerando chave de assinatura (só na primeira vez)", false);
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        Date from = new Date(System.currentTimeMillis() - 86400000L);
        Date to = new Date(from.getTime() + 36500L * 86400000L);
        X500Name n = new X500Name("CN=ZArquive");
        X509v3CertificateBuilder cb = new JcaX509v3CertificateBuilder(n, BigInteger.valueOf(System.currentTimeMillis()), from, to, n, kp.getPublic());
        cert = new JcaX509CertificateConverter().getCertificate(cb.build(new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate())));
        key = kp.getPrivate();
        try (FileOutputStream o = new FileOutputStream(kf)) { o.write(key.getEncoded()); }
        try (FileOutputStream o = new FileOutputStream(cf)) { o.write(cert.getEncoded()); }
    }

    private static String defaultManifest(String pkg, String label, String activity, int minSdk) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"" + pkg + "\" android:versionCode=\"1\" android:versionName=\"1.0\">\n"
            + "<uses-sdk android:minSdkVersion=\"" + minSdk + "\" android:targetSdkVersion=\"34\"/>\n"
            + "<application android:label=\"" + label.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;") + "\">\n"
            + "<activity android:name=\"" + activity + "\" android:exported=\"true\"><intent-filter>"
            + "<action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LAUNCHER\"/>"
            + "</intent-filter></activity></application></manifest>";
    }

    private String detectMain() throws IOException {
        Pattern m = Pattern.compile("static\\s+void\\s+main\\s*\\(");
        Pattern p = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
        for (File f : javaFiles) {
            String t = new String(bytes(f), StandardCharsets.UTF_8);
            if (m.matcher(t).find()) {
                Matcher pm = p.matcher(t);
                String cls = f.getName().replace(".java", "");
                return pm.find() ? pm.group(1) + "." + cls : cls;
            }
        }
        return "";
    }

    private String detectActivity() throws IOException {
        Pattern c = Pattern.compile("class\\s+(\\w+)\\s+extends\\s+(?:android\\.app\\.)?(?:\\w*Activity)\\b");
        Pattern p = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
        for (File f : javaFiles) {
            String t = new String(bytes(f), StandardCharsets.UTF_8);
            Matcher cm = c.matcher(t);
            if (cm.find()) {
                Matcher pm = p.matcher(t);
                return pm.find() ? pm.group(1) + "." + cm.group(1) : cm.group(1);
            }
        }
        return "";
    }

    private File outFile(String name) {
        File d = new File(ctx.getFilesDir(), "out");
        d.mkdirs();
        return new File(d, name);
    }

    private static void collect(File dir, String suffix, List<File> into) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) collect(f, suffix, into);
            else if (f.getName().endsWith(suffix)) into.add(f);
        }
    }

    private static void addTree(ZipOutputStream z, File dir, File base, Set<String> seen) throws IOException {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) { addTree(z, f, base, seen); continue; }
            String n = base.toURI().relativize(f.toURI()).getPath();
            if (n.equals("META-INF/MANIFEST.MF") || !seen.add(n)) continue;
            put(z, n, bytes(f));
        }
    }

    private static void put(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    private static void unzip(byte[] zip, File dir) throws IOException {
        String root = dir.getCanonicalPath() + File.separator;
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(dir, e.getName());
                if (!f.getCanonicalPath().startsWith(root)) throw new IOException("Entrada inválida no ZIP: " + e.getName());
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (FileOutputStream o = new FileOutputStream(f)) { copy(z, o); }
            }
        }
    }

    private static byte[] bytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            copy(in, b);
            return b.toByteArray();
        }
    }

    private static void copy(InputStream in, OutputStream o) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
    }

    private static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }
}

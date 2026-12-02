package com.lucaomemo.zarquive;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

/** Converte um AndroidManifest.xml (texto) para o XML binario do Android (AXML). Sem recursos (@...). */
final class Axml {
    static final String NS = "http://schemas.android.com/apk/res/android";
    private static final Map<String, Integer> ID = new HashMap<>();
    private static final Set<String> INTS = new HashSet<>(Arrays.asList("versionCode", "minSdkVersion", "targetSdkVersion", "maxSdkVersion"));
    private static final Set<String> BOOLS = new HashSet<>(Arrays.asList("exported", "debuggable", "largeHeap", "allowBackup"));
    static {
        ID.put("theme", 0x01010000); ID.put("label", 0x01010001); ID.put("icon", 0x01010002); ID.put("name", 0x01010003);
        ID.put("debuggable", 0x0101000f); ID.put("exported", 0x01010010);
        ID.put("minSdkVersion", 0x0101020c); ID.put("versionCode", 0x0101021b); ID.put("versionName", 0x0101021c);
        ID.put("targetSdkVersion", 0x01010270); ID.put("maxSdkVersion", 0x01010271);
        ID.put("allowBackup", 0x01010280); ID.put("largeHeap", 0x0101035a);
    }

    private static final class Attr { String ns; String name; String value; }
    private static final class El { String name; List<Attr> attrs = new ArrayList<>(); List<El> kids = new ArrayList<>(); }

    private static final class Pool {
        final LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
        int add(String s) {
            Integer i = map.get(s);
            if (i == null) { i = map.size(); map.put(s, i); }
            return i;
        }
    }

    private static final class W {
        final ByteArrayOutputStream o = new ByteArrayOutputStream();
        void u16(int v) { o.write(v & 255); o.write((v >> 8) & 255); }
        void u32(int v) { u16(v & 0xffff); u16((v >>> 16) & 0xffff); }
        void bytes(byte[] b) { o.write(b, 0, b.length); }
        int size() { return o.size(); }
        byte[] get() { return o.toByteArray(); }
    }

    static byte[] encode(String xml, List<String> warnings) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        Document d = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        El root = read(d.getDocumentElement(), warnings);

        TreeMap<Integer, String> byId = new TreeMap<>();
        ids(root, byId);
        Pool pool = new Pool();
        for (String n : byId.values()) pool.add(n);
        int nIds = byId.size();
        int uri = pool.add(NS), prefix = pool.add("android");

        W body = new W();
        body.u16(0x0100); body.u16(16); body.u32(24); body.u32(1); body.u32(-1); body.u32(prefix); body.u32(uri);
        el(root, body, pool, uri);
        body.u16(0x0101); body.u16(16); body.u32(24); body.u32(1); body.u32(-1); body.u32(prefix); body.u32(uri);

        List<String> list = new ArrayList<>(pool.map.keySet());
        int n = list.size();
        W sb = new W();
        int[] off = new int[n];
        for (int i = 0; i < n; i++) {
            off[i] = sb.size();
            String s = list.get(i);
            if (s.length() > 0x7fff) throw new IllegalArgumentException("texto muito longo no manifesto");
            sb.u16(s.length());
            sb.bytes(s.getBytes(StandardCharsets.UTF_16LE));
            sb.u16(0);
        }
        while (sb.size() % 4 != 0) sb.o.write(0);
        int stringsStart = 28 + 4 * n;
        W pw = new W();
        pw.u16(0x0001); pw.u16(28); pw.u32(stringsStart + sb.size());
        pw.u32(n); pw.u32(0); pw.u32(0); pw.u32(stringsStart); pw.u32(0);
        for (int i = 0; i < n; i++) pw.u32(off[i]);
        pw.bytes(sb.get());

        W rm = new W();
        rm.u16(0x0180); rm.u16(8); rm.u32(8 + 4 * nIds);
        for (int id : byId.keySet()) rm.u32(id);

        byte[] b = body.get(), p = pw.get(), r = rm.get();
        W all = new W();
        all.u16(0x0003); all.u16(8); all.u32(8 + p.length + r.length + b.length);
        all.bytes(p); all.bytes(r); all.bytes(b);
        return all.get();
    }

    private static El read(Element e, List<String> warnings) {
        El el = new El();
        el.name = e.getTagName();
        NamedNodeMap am = e.getAttributes();
        for (int i = 0; i < am.getLength(); i++) {
            Node a = am.item(i);
            String k = a.getNodeName(), v = a.getNodeValue();
            if (k.startsWith("xmlns")) continue;
            Attr at = new Attr();
            if (k.startsWith("android:")) {
                at.ns = NS; at.name = k.substring(8); at.value = v;
                if (!ID.containsKey(at.name)) throw new IllegalArgumentException("atributo não suportado nesta etapa: " + k);
                if (v.startsWith("@") || v.startsWith("?")) { warnings.add("AVISO: ignorado " + k + "=" + v + " (recursos ainda não são suportados)"); continue; }
            } else if (k.contains(":")) {
                continue;
            } else {
                at.ns = null; at.name = k; at.value = v;
            }
            el.attrs.add(at);
        }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c.getNodeType() == Node.ELEMENT_NODE) el.kids.add(read((Element) c, warnings));
        return el;
    }

    private static void ids(El e, TreeMap<Integer, String> m) {
        for (Attr a : e.attrs) if (a.ns != null) m.put(ID.get(a.name), a.name);
        for (El k : e.kids) ids(k, m);
    }

    private static void el(El e, W w, Pool pool, int uri) {
        List<Attr> as = new ArrayList<>(e.attrs);
        Collections.sort(as, (x, y) -> {
            if (x.ns != null && y.ns != null) return Integer.compare(ID.get(x.name), ID.get(y.name));
            if (x.ns != null) return -1;
            if (y.ns != null) return 1;
            return x.name.compareTo(y.name);
        });
        int name = pool.add(e.name);
        int n = as.size();
        w.u16(0x0102); w.u16(16); w.u32(36 + 20 * n); w.u32(1); w.u32(-1);
        w.u32(-1); w.u32(name);
        w.u16(20); w.u16(20); w.u16(n); w.u16(0); w.u16(0); w.u16(0);
        for (Attr a : as) {
            int an = pool.add(a.name);
            w.u32(a.ns != null ? uri : -1); w.u32(an);
            if (a.ns != null && INTS.contains(a.name)) {
                w.u32(-1); w.u16(8); w.o.write(0); w.o.write(0x10); w.u32(Integer.decode(a.value.trim()));
            } else if (a.ns != null && BOOLS.contains(a.name)) {
                w.u32(-1); w.u16(8); w.o.write(0); w.o.write(0x12); w.u32("true".equals(a.value.trim()) ? -1 : 0);
            } else {
                int s = pool.add(a.value);
                w.u32(s); w.u16(8); w.o.write(0); w.o.write(0x03); w.u32(s);
            }
        }
        for (El k : e.kids) el(k, w, pool, uri);
        w.u16(0x0103); w.u16(16); w.u32(24); w.u32(1); w.u32(-1); w.u32(-1); w.u32(name);
    }
}

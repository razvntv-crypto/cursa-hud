package ro.razvan.cursahud;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Diagnostic: ține minte ultimele ecrane citite din Bolt/Uber (doar în memorie, pe telefon),
 * ca să vedem exact ce text primește aplicația când HUD-ul nu apare.
 */
public final class Diag {

    private static final int MAX = 6;
    private static final int MAX_CHARS = 4000;
    private static final ArrayDeque<String> entries = new ArrayDeque<>();
    private static String lastText = "";
    static volatile long lastEventAt = 0;
    static volatile String lastEventPkg = "";
    static volatile int eventCount = 0;

    private Diag() {}

    static synchronized void record(CharSequence pkg, String text, String verdict) {
        if (text == null) text = "";
        String key = pkg + "|" + verdict + "|" + text;
        if (key.equals(lastText)) return; // același ecran, nu-l mai salvăm o dată
        lastText = key;
        String t = text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) + " …" : text;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        String entry = "[" + time + "] " + pkg + "\n→ " + verdict + "\n" + (t.isEmpty() ? "(niciun text citit)" : t);
        entries.addFirst(entry);
        while (entries.size() > MAX) entries.removeLast();
        // Ecranele care par ofertă (au km/min sau Acceptă/Refuză) se țin separat,
        // ca să nu fie împinse afară de ecranele de după, când oferta a dispărut.
        String n = OfferParser.normalize(t);
        if (n.contains("accept") || n.contains("refuz") || (n.contains(" km") && n.contains("min"))) {
            lastOffer = entry;
        }
    }

    private static String lastOffer = null;

    static void event(CharSequence pkg) {
        lastEventAt = System.currentTimeMillis();
        lastEventPkg = pkg == null ? "" : pkg.toString();
        eventCount++;
    }

    static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        sb.append("Cursa HUD ").append("1.8").append(" · Android ")
                .append(android.os.Build.VERSION.RELEASE).append(" · ")
                .append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n');
        sb.append("Serviciu rulează: ").append(HudService.instance != null ? "DA" : "NU").append('\n');
        sb.append("Evenimente Bolt/Uber primite: ").append(eventCount);
        if (lastEventAt > 0) {
            sb.append(" (ultimul ").append(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date(lastEventAt)))
                    .append(" de la ").append(lastEventPkg).append(')');
        }
        sb.append("\n\n");
        sb.append("=== ULTIMUL ECRAN CARE PĂREA OFERTĂ ===\n")
                .append(lastOffer == null ? "(niciunul încă)" : lastOffer)
                .append("\n\n=== ULTIMELE ECRANE CITITE ===\n");
        if (entries.isEmpty()) {
            sb.append("Niciun ecran Bolt/Uber citit încă.");
        } else {
            for (String e : entries) sb.append(e).append("\n\n");
        }
        return sb.toString().trim();
    }

    static synchronized void clear() {
        entries.clear();
        lastText = "";
        lastOffer = null;
        eventCount = 0;
        lastEventAt = 0;
        lastEventPkg = "";
    }
}

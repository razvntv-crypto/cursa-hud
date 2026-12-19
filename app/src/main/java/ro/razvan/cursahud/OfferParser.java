package ro.razvan.cursahud;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Scoate preț, km și minute din textul ecranului de ofertă (Bolt / Uber). Fără dependențe Android. */
public final class OfferParser {

    public static final class Offer {
        public double price;
        public double pickupKm, pickupMin;
        public double tripKm, tripMin;
        public double multiplier; // 0 dacă nu există
        public boolean hasPickup;
        public String app; // "BOLT" / "UBER" / "TEST"
        public String pickupAddr, destAddr; // adresele de sub „X min • Y km”, dacă există

        public double totalKm() { return pickupKm + tripKm; }
        public double totalMin() { return pickupMin + tripMin; }

        public String key() {
            return app + "|" + price + "|" + pickupKm + "|" + pickupMin + "|" + tripKm + "|" + tripMin;
        }
    }

    private static final String NUM = "(\\d{1,4}(?:[.,]\\d{1,2})?)";
    private static final String SEP = "\\s*[\\u2022\\u00B7\\u2219\\u22C5.,\\-|/]?\\s*\\(?\\s*";

    // „45,00 lei” / „45.00 RON”
    private static final Pattern PRICE_AFTER = Pattern.compile(NUM + "\\s*(?:lei|ron)\\b");
    // „RON 25,30” / „lei 25,30”
    private static final Pattern PRICE_BEFORE = Pattern.compile("\\b(?:ron|lei)\\s*" + NUM);
    // „11 min • 3.5 km”, „5 min (1.2 km)”
    private static final Pattern LEG_MIN_KM = Pattern.compile(
            "(\\d{1,3})\\s*min\\w*" + SEP + "(\\d{1,3}(?:[.,]\\d{1,2})?)\\s*km\\b");
    // „3.5 km • 11 min”
    private static final Pattern LEG_KM_MIN = Pattern.compile(
            "(\\d{1,3}(?:[.,]\\d{1,2})?)\\s*km\\w*" + SEP + "(\\d{1,3})\\s*min\\b");
    private static final Pattern MULT = Pattern.compile("(\\d[.,]\\d{1,2})\\s*x\\b");

    private static final String[] OFFER_WORDS = {"accept", "refuz", "declin", "respinge", "ignora", "interested", "interesat", "match", "net of service fee"};

    private static final Pattern UBER_LEG = Pattern.compile(
        "(?<!\\d)(\\d{1,3})\\s*(?:min(?:ute)?s?|m[i1l]ns?)\\s*[|\\s(]*" +
        "(\\d{1,3}(?:[.,]\\s*\\d{1,2})?)\\s*[|\\s]*k\\s*m\\s*[)|\\s]*(away|trip)\\b");

    public static Offer parseUber(String raw) {
        if (raw == null) return null;
        String t = normalize(raw);
        Matcher m = UBER_LEG.matcher(t);
        Offer o = new Offer();
        o.price = findPrice(t);
        if (o.price <= 0) return null;
        boolean pickup = false, trip = false;
        while (m.find()) {
            double minutes = num(m.group(1));
            double km = num(m.group(2).replaceAll("\\s+", ""));
            if ("away".equals(m.group(3))) {
                if (pickup && (o.pickupKm != km || o.pickupMin != minutes)) return null;
                pickup = true; o.pickupKm = km; o.pickupMin = minutes;
            } else {
                if (trip && (o.tripKm != km || o.tripMin != minutes)) return null;
                trip = true; o.tripKm = km; o.tripMin = minutes;
            }
        }
        if (pickup && trip && o.tripKm > 0 && o.tripMin > 0) {
            o.hasPickup = true;
            return o;
        }
        // Other languages/layouts: require exactly two distinct complete legs.
        // Never reinterpret a lone pickup as the entire trip.
        if (t.contains("away") || t.contains("trip")) return null;
        List<double[]> legs = findLegs(t);
        if (legs.size() != 2 || (legs.get(0)[0] == legs.get(1)[0] && legs.get(0)[1] == legs.get(1)[1])) return null;
        Offer fallback = parse(raw, true);
        return fallback != null && fallback.hasPickup && fallback.tripKm > 0 ? fallback : null;
    }

    private OfferParser() {}

    public static String normalize(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return n.toLowerCase(Locale.ROOT).replace(' ', ' ');
    }

    /** De ce n-a fost recunoscută oferta (pentru ecranul de diagnostic). */
    public static String why(String raw, boolean requireOfferWords) {
        if (raw == null || raw.isEmpty()) return "niciun text";
        String t = normalize(raw);
        if (requireOfferWords) {
            boolean any = false;
            for (String w : OFFER_WORDS) if (t.contains(w)) { any = true; break; }
            if (!any) return "nu e ofertă (lipsește Acceptă/Refuză/Match)";
        }
        if (findPrice(t) <= 0) return "n-am găsit prețul (lei/RON)";
        if (findLegs(t).isEmpty()) return "n-am găsit „X min · Y km”";
        return "OK";
    }

    /** @param raw textul tuturor nodurilor, despărțit prin " | " */
    public static Offer parse(String raw, boolean requireOfferWords) {
        if (raw == null || raw.isEmpty()) return null;
        String t = normalize(raw);

        if (requireOfferWords) {
            boolean any = false;
            for (String w : OFFER_WORDS) if (t.contains(w)) { any = true; break; }
            if (!any) return null;
        }

        double price = findPrice(t);
        if (price <= 0) return null;

        List<double[]> legs = findLegs(t); // fiecare: {min, km}
        if (legs.isEmpty()) return null;

        Offer o = new Offer();
        o.price = price;
        if (legs.size() >= 2) {
            o.hasPickup = true;
            o.pickupMin = legs.get(0)[0];
            o.pickupKm = legs.get(0)[1];
            o.tripMin = legs.get(1)[0];
            o.tripKm = legs.get(1)[1];
        } else {
            o.tripMin = legs.get(0)[0];
            o.tripKm = legs.get(0)[1];
        }
        if (o.totalKm() <= 0) return null;

        List<String> addrs = findAddresses(raw);
        if (o.hasPickup) {
            if (addrs.size() >= 1) o.pickupAddr = addrs.get(0);
            if (addrs.size() >= 2) o.destAddr = addrs.get(1);
        } else if (addrs.size() >= 1) {
            o.destAddr = addrs.get(0);
        }

        Matcher m = MULT.matcher(t);
        if (m.find()) {
            double x = num(m.group(1));
            if (x > 1.0 && x < 5.0) o.multiplier = x;
        }
        return o;
    }

    /**
     * Adresa e nodul de text imediat după „X min • Y km” (așa le pune Bolt:
     * „6 min • 3 km | Strada Liviu Rebreanu 2C, București | 7 min • 2.2 km | Calea Vitan 289, București”).
     */
    static List<String> findAddresses(String raw) {
        List<String> out = new ArrayList<>();
        String[] seg = raw.split("\\s*\\|\\s*");
        for (int i = 0; i < seg.length - 1; i++) {
            String n = normalize(seg[i]);
            if (!(LEG_MIN_KM.matcher(n).find() || LEG_KM_MIN.matcher(n).find())) continue;
            String next = seg[i + 1].trim();
            String nn = normalize(next);
            boolean looksLikeAddress = next.length() >= 4 && next.matches(".*\\p{L}{2,}.*")
                    && !LEG_MIN_KM.matcher(nn).find() && !LEG_KM_MIN.matcher(nn).find()
                    && !PRICE_AFTER.matcher(nn).find() && !PRICE_BEFORE.matcher(nn).find()
                    && !nn.contains("accept") && !nn.contains("refuz") && !nn.contains("declin");
            if (!looksLikeAddress) continue;
            // Adresă ruptă pe două rânduri: „Strada X 2,” + „București 032087”
            if (next.endsWith(",") && i + 2 < seg.length) {
                String cont = seg[i + 2].trim();
                String cn = normalize(cont);
                if (cont.length() > 1 && cont.length() < 40
                        && !LEG_MIN_KM.matcher(cn).find() && !LEG_KM_MIN.matcher(cn).find()
                        && !cn.contains("accept") && !cn.contains("refuz") && !cn.contains("declin")) {
                    next = next + " " + cont;
                }
            }
            out.add(next);
        }
        return out;
    }

    private static double findPrice(String t) {
        // Preferă prețul urmat de „net” (cum scrie Bolt), altfel primul găsit.
        double first = -1;
        int firstPos = Integer.MAX_VALUE;
        for (Pattern p : new Pattern[]{PRICE_AFTER, PRICE_BEFORE}) {
            Matcher m = p.matcher(t);
            while (m.find()) {
                double v = num(m.group(1));
                if (v < 3 || v > 5000) continue;
                String after = t.substring(m.end(), Math.min(t.length(), m.end() + 12));
                if (after.contains("net")) return v;
                if (m.start() < firstPos) { firstPos = m.start(); first = v; }
            }
        }
        return first;
    }

    private static List<double[]> findLegs(String t) {
        List<int[]> pos = new ArrayList<>();
        List<double[]> legs = new ArrayList<>();
        Matcher a = LEG_MIN_KM.matcher(t);
        while (a.find()) {
            legs.add(new double[]{num(a.group(1)), num(a.group(2))});
            pos.add(new int[]{a.start()});
        }
        if (legs.isEmpty()) {
            Matcher b = LEG_KM_MIN.matcher(t);
            while (b.find()) {
                legs.add(new double[]{num(b.group(2)), num(b.group(1))});
                pos.add(new int[]{b.start()});
            }
        }
        return legs;
    }

    private static double num(String s) {
        try {
            return Double.parseDouble(s.replace(',', '.'));
        } catch (Exception e) {
            return 0;
        }
    }
}

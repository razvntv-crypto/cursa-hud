package ro.razvan.cursahud;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Mini-hartă cu preluarea și destinația, ca la Uber.
 * Adrese → coordonate: Nominatim (OpenStreetMap). Hartă: tile-uri OpenStreetMap. Traseu: OSRM.
 * Totul pe fire separate; rezultatul vine pe firul principal.
 */
final class MiniMap {

    static final class Result {
        Bitmap map;       // null dacă n-a mers
        String zone;      // „→ Vitan, Sector 3 · 4,1 km de centru”
        boolean outskirts;
    }

    interface Callback {
        void done(String key, Result r);
    }

    private static final class Geo {
        double lat, lon;
        String area, district, locality, county;
    }

    private static final String UA = "CursaHUD/1.6 (github.com/razvntv-crypto/cursa-hud)";
    private static final int TILE = 512; // tile-uri @2x
    private static final double CENTER_LAT = 44.4355, CENTER_LON = 26.1025; // Piața Universității

    private static final ExecutorService main = Executors.newSingleThreadExecutor();
    private static final ExecutorService tilePool = Executors.newFixedThreadPool(4);
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> tiles = new LruCache<>(48);
    private static final Map<String, Geo> geoCache = new LinkedHashMap<String, Geo>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Geo> e) { return size() > 200; }
    };
    private static long lastNominatim = 0;

    private MiniMap() {}

    static void load(OfferParser.Offer o, String key, int wPx, int hPx, float density, Callback cb) {
        final String pickup = o.pickupAddr, dest = o.destAddr;
        main.execute(() -> {
            Result r = new Result();
            try {
                Geo d = geocode(dest);
                Geo p = pickup != null ? geocode(pickup) : null;
                if (d != null) {
                    r.zone = zoneText(d);
                    r.outskirts = isOutskirts(d);
                    // Preluarea găsită aiurea (peste 30 km de destinație) → o ignorăm.
                    if (p != null && km(p.lat, p.lon, d.lat, d.lon) > 30) p = null;
                    List<double[]> route = p != null ? route(p, d) : null;
                    r.map = render(p, d, route, wPx, hPx, density);
                }
            } catch (Exception ignored) {}
            ui.post(() -> cb.done(key, r));
        });
    }

    // ---------- Geocodare ----------

    private static Geo geocode(String addr) {
        if (addr == null || addr.trim().isEmpty()) return null;
        String a = addr.replaceAll("\\s+", " ").trim();
        synchronized (geoCache) {
            if (geoCache.containsKey(a)) return geoCache.get(a);
        }
        List<String> tries = new ArrayList<>();
        tries.add(a);
        int comma = a.indexOf(',');
        if (comma > 0 && comma < a.length() - 2) tries.add(a.substring(comma + 1).trim()); // „Intrarea principală, Hotel Caro” → „Hotel Caro”
        Geo g = null;
        for (String q : tries) {
            g = nominatim(q);
            if (g != null) break;
        }
        synchronized (geoCache) {
            geoCache.put(a, g);
        }
        return g;
    }

    private static Geo nominatim(String q) {
        try {
            // Regula Nominatim: max 1 cerere/secundă.
            long wait = 1100 - (System.currentTimeMillis() - lastNominatim);
            if (wait > 0) Thread.sleep(wait);
            lastNominatim = System.currentTimeMillis();

            String url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&addressdetails=1"
                    + "&countrycodes=ro&accept-language=ro&viewbox=25.85,44.62,26.35,44.28"
                    + "&q=" + URLEncoder.encode(q, "UTF-8");
            String body = new String(get(url, 5000), "UTF-8");
            JSONArray arr = new JSONArray(body);
            if (arr.length() == 0) return null;
            JSONObject o = arr.getJSONObject(0);
            Geo g = new Geo();
            g.lat = Double.parseDouble(o.getString("lat"));
            g.lon = Double.parseDouble(o.getString("lon"));
            JSONObject ad = o.optJSONObject("address");
            if (ad != null) {
                g.area = first(ad, "suburb", "neighbourhood", "quarter", "residential");
                g.district = first(ad, "city_district");
                g.locality = first(ad, "city", "town", "village", "municipality");
                g.county = first(ad, "county");
            }
            return g;
        } catch (Exception e) {
            return null;
        }
    }

    private static String first(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    private static boolean inBucharest(Geo g) {
        return g.locality != null && OfferParser.normalize(g.locality).contains("bucuresti");
    }

    private static boolean isOutskirts(Geo g) {
        return !inBucharest(g);
    }

    private static String zoneText(Geo g) {
        StringBuilder sb = new StringBuilder("→ ");
        if (inBucharest(g)) {
            if (g.area != null) sb.append(g.area);
            if (g.district != null) sb.append(g.area != null ? ", " : "").append(g.district);
            if (g.area == null && g.district == null) sb.append("București");
        } else {
            sb.append(g.locality != null ? g.locality : (g.county != null ? g.county : "?"));
            if (g.county != null && g.locality != null) sb.append(" (").append(g.county.replace("Județul ", "")).append(')');
            sb.append("  ⚠ în afara Bucureștiului");
        }
        return sb.toString();
    }

    // ---------- Traseu pe străzi (OSRM) ----------

    /** Lista de puncte [lat, lon] a traseului cu mașina, sau null dacă n-a mers. */
    private static List<double[]> route(Geo a, Geo b) {
        try {
            String url = String.format(Locale.US,
                    "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson",
                    a.lon, a.lat, b.lon, b.lat);
            JSONObject o = new JSONObject(new String(get(url, 5000), "UTF-8"));
            JSONArray coords = o.getJSONArray("routes").getJSONObject(0)
                    .getJSONObject("geometry").getJSONArray("coordinates");
            List<double[]> pts = new ArrayList<>(coords.length());
            for (int i = 0; i < coords.length(); i++) {
                JSONArray c = coords.getJSONArray(i);
                pts.add(new double[]{c.getDouble(1), c.getDouble(0)});
            }
            return pts.size() >= 2 ? pts : null;
        } catch (Exception e) {
            return null;
        }
    }

    static double km(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.sqrt(a));
    }

    // ---------- Hartă ----------

    private static double px(double lon, int z) {
        return (lon + 180.0) / 360.0 * TILE * Math.pow(2, z);
    }

    private static double py(double lat, int z) {
        double s = Math.sin(Math.toRadians(lat));
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * TILE * Math.pow(2, z);
    }

    private static Bitmap render(Geo p, Geo d, List<double[]> route, int w, int h, float density) throws Exception {
        int pad = Math.round(30 * density);
        int z;
        double cx, cy;
        // Punctele care trebuie să încapă: tot traseul (sau doar preluare + destinație).
        List<double[]> fit = new ArrayList<>();
        if (route != null) fit.addAll(route);
        if (p != null) fit.add(new double[]{p.lat, p.lon});
        fit.add(new double[]{d.lat, d.lon});
        if (fit.size() == 1) {
            z = 14;
            cx = px(d.lon, z);
            cy = py(d.lat, z);
        } else {
            double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
            for (double[] q : fit) {
                minLat = Math.min(minLat, q[0]); maxLat = Math.max(maxLat, q[0]);
                minLon = Math.min(minLon, q[1]); maxLon = Math.max(maxLon, q[1]);
            }
            for (z = 16; z > 9; z--) {
                double dx = px(maxLon, z) - px(minLon, z);
                double dy = py(minLat, z) - py(maxLat, z);
                // pinul destinației are ~32dp deasupra punctului: rezervăm loc sus
                if (dx <= w - 2 * pad && dy <= h - 2 * pad - 24 * density) break;
            }
            cx = (px(minLon, z) + px(maxLon, z)) / 2;
            cy = (py(minLat, z) + py(maxLat, z)) / 2 - 12 * density;
        }
        double left = cx - w / 2.0, top = cy - h / 2.0;

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(0xFFE9E6E1);

        int n = 1 << z;
        int tx0 = (int) Math.floor(left / TILE), tx1 = (int) Math.floor((left + w - 1) / TILE);
        int ty0 = (int) Math.floor(top / TILE), ty1 = (int) Math.floor((top + h - 1) / TILE);
        List<int[]> need = new ArrayList<>();
        List<Future<Bitmap>> jobs = new ArrayList<>();
        for (int ty = ty0; ty <= ty1; ty++) {
            for (int tx = tx0; tx <= tx1; tx++) {
                if (ty < 0 || ty >= n) continue;
                final int fx = ((tx % n) + n) % n, fy = ty, fz = z;
                need.add(new int[]{tx, ty});
                jobs.add(tilePool.submit(() -> tile(fz, fx, fy)));
            }
        }
        Paint tp = new Paint(Paint.FILTER_BITMAP_FLAG);
        for (int i = 0; i < jobs.size(); i++) {
            Bitmap t = null;
            try { t = jobs.get(i).get(); } catch (Exception ignored) {}
            if (t == null) continue;
            int[] k = need.get(i);
            // Tile-urile OSM au 256 px; le întindem pe 512 ca textul de pe hartă să fie lizibil.
            float x0 = (float) (k[0] * (double) TILE - left), y0 = (float) (k[1] * (double) TILE - top);
            c.drawBitmap(t, null, new RectF(x0, y0, x0 + TILE, y0 + TILE), tp);
        }

        float dX = (float) (px(d.lon, z) - left), dY = (float) (py(d.lat, z) - top);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (route != null) {
            // Traseul pe străzi, ca la Uber: contur alb + linie albastră
            Path rp = new Path();
            for (int i = 0; i < route.size(); i++) {
                float x = (float) (px(route.get(i)[1], z) - left), y = (float) (py(route.get(i)[0], z) - top);
                if (i == 0) rp.moveTo(x, y); else rp.lineTo(x, y);
            }
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setStrokeWidth(8 * density);
            stroke.setColor(Color.WHITE);
            c.drawPath(rp, stroke);
            stroke.setStrokeWidth(5 * density);
            stroke.setColor(0xFF1A5CFF);
            c.drawPath(rp, stroke);
        }
        if (p != null) {
            float pX = (float) (px(p.lon, z) - left), pY = (float) (py(p.lat, z) - top);
            if (route == null) {
                // Fără traseu: măcar direcția, punctat
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(4 * density);
                stroke.setColor(0xCC1F2430);
                stroke.setStrokeCap(Paint.Cap.ROUND);
                stroke.setPathEffect(new DashPathEffect(new float[]{8 * density, 7 * density}, 0));
                c.drawLine(pX, pY, dX, dY, stroke);
                stroke.setPathEffect(null);
            }
            dot(c, pX, pY, 0xFF2EAD5B, density);
        }
        pin(c, dX, dY, 0xFFE5383B, density);

        // Atribuire (obligatorie pentru OSM / CARTO)
        Paint at = new Paint(Paint.ANTI_ALIAS_FLAG);
        at.setTextSize(9 * density);
        at.setColor(0xFF444444);
        String attr = "© OpenStreetMap · OSRM";
        float tw = at.measureText(attr);
        Paint ab = new Paint();
        ab.setColor(0xB3FFFFFF);
        c.drawRect(w - tw - 8 * density, h - 14 * density, w, h, ab);
        c.drawText(attr, w - tw - 4 * density, h - 4 * density, at);
        return bmp;
    }

    private static void dot(Canvas c, float x, float y, int color, float dn) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        c.drawCircle(x, y, 9 * dn, p);
        p.setColor(color);
        c.drawCircle(x, y, 6.5f * dn, p);
    }

    private static void pin(Canvas c, float x, float y, int color, float dn) {
        // Vârful pinului e exact pe destinație.
        float r = 10 * dn, cyHead = y - 22 * dn;
        Path path = new Path();
        path.moveTo(x, y);
        path.lineTo(x - r * 0.72f, cyHead + r * 0.6f);
        path.arcTo(new RectF(x - r, cyHead - r, x + r, cyHead + r), 145, 250);
        path.close();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0x55000000);
        c.drawOval(new RectF(x - 6 * dn, y - 2 * dn, x + 6 * dn, y + 2 * dn), p);
        p.setColor(color);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2 * dn);
        p.setColor(Color.WHITE);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(x, cyHead, 3.8f * dn, p);
    }

    private static Bitmap tile(int z, int x, int y) {
        String k = z + "/" + x + "/" + y;
        Bitmap b = tiles.get(k);
        if (b != null) return b;
        try {
            // Serverul oficial OpenStreetMap: fără cheie, cere doar User-Agent care identifică aplicația.
            byte[] data = get("https://tile.openstreetmap.org/" + k + ".png", 4000);
            b = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (b != null) tiles.put(k, b);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] get(String url, int timeoutMs) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(timeoutMs);
        con.setReadTimeout(timeoutMs);
        con.setRequestProperty("User-Agent", UA);
        try (InputStream in = con.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return out.toByteArray();
        } finally {
            con.disconnect();
        }
    }
}

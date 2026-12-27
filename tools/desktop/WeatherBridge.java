package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.os.SystemClock;
import android.os.FileObserver;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

final class WeatherBridge {
    private static final String[][] CITIES = {
        {"Cupertino", "37.32", "-122.03"}, {"Beijing", "39.90", "116.41"},
        {"Shanghai", "31.23", "121.47"}, {"Guangzhou", "23.13", "113.26"},
        {"Shenzhen", "22.54", "114.06"}, {"Hangzhou", "30.27", "120.16"},
        {"Chengdu", "30.57", "104.07"}, {"Wuhan", "30.59", "114.31"},
        {"Hong Kong", "22.32", "114.17"}, {"Taipei", "25.03", "121.57"},
        {"Singapore", "1.29", "103.85"}, {"Tokyo", "35.68", "139.69"},
        {"London", "51.51", "-0.13"}, {"New York", "40.71", "-74.01"},
        {"San Francisco", "37.77", "-122.42"}
    };
    private static final String CHOICE = "city";
    private static final int REFRESH = 1800;
    private static final String AUTO = "Current Location";
    private static volatile WeakReference<Activity> panel = new WeakReference<>(null);
    private static WeatherBridge current;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final File directory;
    private final FileObserver observer;
    private ScheduledFuture<?> pending;
    private int retry = 60;
    private final boolean apple;
    private String selected;
    private Location fix;
    private Location anchor;
    private volatile long generation;
    private boolean cachedHere;
    private long nextApple;
    private String appleStatus = "unavailable";
    private final File socketPath;
    private JSONObject failure;

    static synchronized void foreground(Activity activity) {
        if (!Kernel.legacy(activity)) return;
        panel = new WeakReference<>(activity);
        if (current != null && AUTO.equals(current.selected)) current.reset();
    }

    static synchronized void background(Activity activity) {
        if (panel.get() != activity) return;
        panel.clear();
        if (current == null) return;
        current.fix = null;
        if (AUTO.equals(current.selected)) {
            current.generation++;
            if (current.pending != null) current.pending.cancel(false);
        }
    }

    static synchronized void permissionChanged(Activity activity) {
        if (panel.get() == activity && current != null && AUTO.equals(current.selected)) current.reset();
    }

    static synchronized void providerChanged() {
        if (current == null || panel.get() == null) return;
        if (!enabled(panel.get())) current.fix = null;
        if (AUTO.equals(current.selected)) current.reset();
    }

    private static boolean enabled(Activity activity) {
        if (activity == null || !LocationLink.granted(activity)) return false;
        LocationManager lm = activity.getSystemService(LocationManager.class);
        if (lm == null) return false;
        return Build.VERSION.SDK_INT >= 28 ? lm.isLocationEnabled()
                : lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private static boolean recent(Location value) {
        if (value == null) return false;
        long age = SystemClock.elapsedRealtimeNanos() - value.getElapsedRealtimeNanos();
        return age >= 0 && age <= 120000000000L && Math.abs(value.getLatitude()) <= 90
                && Math.abs(value.getLongitude()) <= 180 && (!value.hasAccuracy() || value.getAccuracy() <= 20000);
    }

    static synchronized void location(Location value) {
        WeatherBridge bridge = current;
        if (bridge == null || panel.get() == null || !recent(value)) return;
        if (bridge.fix != null && value.getElapsedRealtimeNanos() <= bridge.fix.getElapsedRealtimeNanos()) return;
        boolean first = !recent(bridge.fix);
        bridge.fix = new Location(value);
        if (!AUTO.equals(bridge.selected)) return;
        boolean moved = bridge.anchor == null || value.distanceTo(bridge.anchor) >= Math.max(4000f, value.getAccuracy());
        if (moved) {
            bridge.cachedHere = false;
            bridge.anchor = new Location(value);
        }
        if (first || moved) bridge.reset();
    }

    private static String nearby(Location point) {
        if (point == null) return null;
        float[] distance = new float[1];
        float best = 20000;
        String name = null;
        for (String[] city : CITIES) {
            Location.distanceBetween(point.getLatitude(), point.getLongitude(),
                    Double.parseDouble(city[1]), Double.parseDouble(city[2]), distance);
            if (distance[0] < best) {
                best = distance[0];
                name = city[0];
            }
        }
        return name;
    }

    static synchronized void start(Context context) {
        if (!Kernel.legacy(context) || current != null) return;
        File root = new File(Kernel.home(context), "root");
        File dir = new File(root, "private/var/idroid/weather");
        if (!dir.mkdirs() && !dir.isDirectory()) return;
        current = new WeatherBridge(dir, new File(root, "usr/libexec/hakios-weather").isFile(),
                new File(root, "private/var/run/hakios-weather.sock"));
        current.observer.startWatching();
        current.reset();
    }

    static synchronized void stop() {
        if (current == null) return;
        current.observer.stopWatching();
        current.generation++;
        current.worker.shutdownNow();
        current = null;
    }

    @SuppressWarnings("deprecation")
    private WeatherBridge(File dir, boolean apple, File socketPath) {
        this.apple = apple;
        this.socketPath = socketPath;
        new File(dir, "request.json").delete();
        new File(dir, "response.json").delete();
        directory = dir;
        selected = city()[0];
        worker.setRemoveOnCancelPolicy(true);
        observer = new FileObserver(dir.getPath(), FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE | FileObserver.DELETE) {
            @Override public void onEvent(int event, String path) {
                if (CHOICE.equals(path)) {
                    synchronized (WeatherBridge.class) {
                        if (current == WeatherBridge.this) reset();
                    }
                }
            }
        };
    }

    private void reset() {
        generation++;
        schedule(0);
    }

    private void schedule(int seconds) {
        long ticket = generation;
        if (pending != null) pending.cancel(false);
        pending = worker.schedule(() -> update(ticket), seconds, TimeUnit.SECONDS);
    }

    private static String read(InputStream stream) throws IOException {
        try (InputStream input = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            for (int n; (n = input.read(buf)) != -1;) {
                if (out.size() + n > 16384) throw new IOException("Oversize forecast");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    private String[] city() {
        File choice = new File(directory, CHOICE);
        if (choice.isFile()) {
            try {
                String name = read(new FileInputStream(choice)).trim();
                if (AUTO.equals(name)) return new String[]{AUTO};
                for (String[] city : CITIES) if (name.equals(city[0])) return city;
            } catch (IOException ignored) {
            }
        }
        return CITIES[0];
    }

    private static int number(double value, int min, int max) throws JSONException {
        if (!(value >= min && value <= max)) throw new JSONException("Forecast value out of range");
        return (int)Math.round(value);
    }

    private static JSONObject request(String[] city) throws IOException, JSONException {
        URL url = new URL("https://api.open-meteo.com/v1/forecast?latitude=" + city[1] + "&longitude=" + city[2]
                + "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min,weather_code"
                + "&timezone=auto&forecast_days=7&timeformat=unixtime");
        HttpsURLConnection connection = (HttpsURLConnection)url.openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(false);
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("Open-Meteo HTTP " + status);
            JSONObject source = new JSONObject(read(connection.getInputStream()));
            JSONObject now = source.getJSONObject("current");
            JSONObject daily = source.getJSONObject("daily");
            long time = now.getLong("time");
            long age = System.currentTimeMillis() / 1000 - time;
            if (age < -900 || age > 3600) throw new JSONException("Forecast expired");
            JSONArray days = new JSONArray();
            for (int i = 0; i < 7; i++) {
                int low = number(daily.getJSONArray("temperature_2m_min").getDouble(i), -100, 70);
                int high = number(daily.getJSONArray("temperature_2m_max").getDouble(i), -100, 70);
                int code = number(daily.getJSONArray("weather_code").getDouble(i), 0, 99);
                if (high < low) throw new JSONException("Inverted range");
                days.put(new JSONObject().put("time", daily.getJSONArray("time").getLong(i))
                        .put("low", low).put("high", high).put("code", code));
            }
            return new JSONObject().put("time", time).put("offset", number(source.getDouble("utc_offset_seconds"), -43200, 50400))
                    .put("temperature", number(now.getDouble("temperature_2m"), -100, 70))
                    .put("code", number(now.getDouble("weather_code"), 0, 99)).put("day", number(now.getDouble("is_day"), 0, 1))
                    .put("days", days);
        } finally {
            connection.disconnect();
        }
    }

    private JSONObject cached(String city) {
        try {
            JSONObject snapshot = new JSONObject(read(new FileInputStream(new File(directory, "weather.json"))));
            if (city.equals(snapshot.getString("city"))) return snapshot.optJSONObject("forecast");
        } catch (IOException | JSONException ignored) {
        }
        return null;
    }

    private static void write(File path, JSONObject value) throws IOException {
        AtomicFile file = new AtomicFile(path);
        FileOutputStream output = file.startWrite();
        try {
            output.write(value.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException e) {
            file.failWrite(output);
            throw e;
        }
    }

    private void publish(long ticket, String city, JSONObject forecast, String state) throws IOException, JSONException {
        JSONArray cities = new JSONArray().put(AUTO);
        for (String[] item : CITIES) cities.put(item[0]);
        JSONObject snapshot = new JSONObject().put("city", city).put("cities", cities)
                .put("forecast", forecast).put("state", state);
        if (AUTO.equals(city)) snapshot.put("weatherkit", appleStatus).put("weatherkitError", failure);
        synchronized (WeatherBridge.class) {
            if (current != this || ticket != generation) return;
            if (AUTO.equals(city) && forecast != null) {
                if (!enabled(panel.get())) return;
                snapshot.put("nearby", nearby(anchor));
            }
            write(new File(directory, "weather.json"), snapshot);
            cachedHere = AUTO.equals(city) && forecast != null;
        }
    }

    private LocalSocket connect(long ticket, long until) throws InterruptedException, IOException {
        LocalSocketAddress target = new LocalSocketAddress(socketPath.getPath(), LocalSocketAddress.Namespace.FILESYSTEM);
        do {
            if (generation != ticket) throw new InterruptedException();
            if (socketPath.exists()) {
                LocalSocket socket = new LocalSocket();
                try {
                    socket.connect(target);
                    return socket;
                } catch (IOException e) {
                    socket.close();
                }
            }
            Thread.sleep(150);
        } while (SystemClock.elapsedRealtime() < until);
        return null;
    }

    private JSONObject exchange(long ticket, JSONObject request)
            throws InterruptedException, JSONException, IOException, ErrnoException {
        long until = SystemClock.elapsedRealtime() + 8000;
        try (LocalSocket socket = connect(ticket, until - 5000)) {
            if (socket == null) return null;
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("Unexpected weather service");
            socket.setSoTimeout(1500);
            if (ticket != generation || !enabled(panel.get())) throw new InterruptedException();
            socket.getOutputStream().write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            StructPollfd poll = new StructPollfd();
            poll.fd = socket.getFileDescriptor();
            poll.events = (short)OsConstants.POLLIN;
            StructPollfd[] fds = {poll};
            while (SystemClock.elapsedRealtime() < until) {
                if (ticket != generation) throw new InterruptedException();
                if (Os.poll(fds, 250) == 0) continue;
                JSONObject response = new JSONObject(read(socket.getInputStream()));
                if (!request.getString("id").equals(response.optString("id")))
                    throw new IOException("Unexpected weather response");
                return response;
            }
        }
        return null;
    }

    private JSONObject weatherKit(long ticket, String[] point) throws InterruptedException {
        if (!apple || SystemClock.elapsedRealtime() < nextApple) return null;
        failure = null;
        try {
            JSONObject response = exchange(ticket, new JSONObject().put("id", UUID.randomUUID().toString())
                    .put("time", System.currentTimeMillis() / 1000)
                    .put("latitude", Double.parseDouble(point[1])).put("longitude", Double.parseDouble(point[2])));
            if (generation != ticket) throw new InterruptedException();
            if (response == null) {
                appleStatus = socketPath.exists() ? "timeout" : "unavailable";
            } else if (response.has("error")) {
                String domain = response.getString("error");
                int code = response.getInt("code");
                failure = new JSONObject().put("domain", domain).put("code", code);
                if ("HakiOS.WeatherKit.Authorization".equals(domain) && code > 0) {
                    failure.put("missing", response.getJSONArray("missing"));
                    appleStatus = "missing_entitlement";
                    nextApple = Long.MAX_VALUE;
                    return null;
                }
                if ("NSCocoaErrorDomain".equals(domain) && code == 4097) appleStatus = "interrupted";
                else if (domain.contains("Auth") || domain.contains("JWT")) appleStatus = "auth";
                else appleStatus = "error";
            } else {
                JSONObject data = response.getJSONObject("forecast");
                if (data.getJSONArray("days").length() != 7 || !data.has("symbol") ||
                        Math.abs(System.currentTimeMillis() / 1000 - data.getLong("time")) > 3600)
                    throw new JSONException("Incomplete forecast");
                int offset = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
                appleStatus = "ready";
                return data.put("offset", offset).put("source", "WeatherKit");
            }
        } catch (IOException | JSONException | ErrnoException e) {
            if (ticket != generation) throw new InterruptedException();
            appleStatus = "error";
        }
        nextApple = SystemClock.elapsedRealtime() + (appleStatus.equals("auth") ? 1800000 : 300000);
        return null;
    }

    private void update(long ticket) {
        String[] point = city();
        String name = point[0];
        boolean automatic = AUTO.equals(name);
        JSONObject data = null;
        int delay = REFRESH;
        try {
            boolean reuse;
            synchronized (WeatherBridge.class) {
                if (ticket != generation) return;
                if (!name.equals(selected)) retry = 60;
                selected = name;
                if (automatic) {
                    Activity activity = panel.get();
                    if (activity == null) return;
                    if (!LocationLink.granted(activity)) {
                        publish(ticket, name, null, "permission");
                        activity.runOnUiThread(() -> {
                            synchronized (WeatherBridge.class) {
                                if (ticket == generation && panel.get() == activity) LocationLink.ask(activity);
                            }
                        });
                        return;
                    }
                    if (!enabled(activity)) {
                        fix = null;
                        publish(ticket, name, null, "disabled");
                        schedule(60);
                        return;
                    }
                    if (!recent(fix)) {
                        if (!cachedHere || fix == null) publish(ticket, name, null, "locating");
                        schedule(60);
                        return;
                    }
                    if (anchor == null) anchor = new Location(fix);
                    point = new String[]{AUTO, String.valueOf(Math.round(fix.getLatitude() * 100) / 100.0),
                            String.valueOf(Math.round(fix.getLongitude() * 100) / 100.0)};
                } else {
                    anchor = null;
                    cachedHere = false;
                }
                reuse = !automatic || cachedHere;
            }
            if (reuse) data = cached(name);
            long age = data == null ? Long.MAX_VALUE : System.currentTimeMillis() / 1000 - data.optLong("time");
            if (age < -900 || age >= 21600 || data == null || data.optJSONArray("days") == null ||
                    data.optJSONArray("days").length() != 7 || !data.has("temperature")) data = null;
            if (data == null || age >= REFRESH) {
                if (data == null) publish(ticket, name, null, "loading");
                JSONObject fresh = automatic ? weatherKit(ticket, point) : null;
                if (generation != ticket || (automatic && !enabled(panel.get()))) return;
                if (fresh == null) fresh = request(point).put("source", "Open-Meteo");
                publish(ticket, name, fresh, "ready");
            } else {
                publish(ticket, name, data, "ready");
                delay = REFRESH - (int)age;
            }
            retry = 60;
        } catch (InterruptedException stopped) {
            return;
        } catch (IOException | JSONException | SecurityException e) {
            Log.w("WeatherBridge", "Forecast unavailable: " + e.getClass().getSimpleName());
            delay = retry;
            retry = Math.min(retry * 2, REFRESH);
            try {
                publish(ticket, name, data, "offline");
            } catch (IOException | JSONException writeError) {
                Log.w("WeatherBridge", "Cannot update weather cache");
            }
        }
        synchronized (WeatherBridge.class) {
            if (this == current && generation == ticket) schedule(delay);
        }
    }
}

package com.example.locationtracker;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

final class CalDavClient {
    private static final String DAV = "DAV:";
    private static final String CALDAV = "urn:ietf:params:xml:ns:caldav";
    private static final MediaType XML = MediaType.get("application/xml; charset=utf-8");
    private static final MediaType ICALENDAR = MediaType.get("text/calendar; charset=utf-8");
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build();

    private final HttpUrl collection;
    private final String authorization;

    CalDavClient(String url, String username, String password) {
        HttpUrl parsed = HttpUrl.get(url);
        if (!parsed.isHttps() || !parsed.encodedUsername().isEmpty() || !parsed.encodedPassword().isEmpty()
                || parsed.query() != null || parsed.fragment() != null || parsed.encodedPath().equals("/")
                || username.isBlank() || username.contains(":") || password.isEmpty()) {
            throw new IllegalArgumentException("Expected a complete HTTPS calendar URL and login");
        }
        collection = parsed.encodedPath().endsWith("/") ? parsed : parsed.newBuilder().addPathSegment("").build();
        authorization = Credentials.basic(username, password, StandardCharsets.UTF_8);
    }

    String collectionUrl() {
        return collection.toString();
    }

    // Check the collection without creating a test event or requesting any appointment data.
    void checkCalendar() throws IOException {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>
                """;
        Request request = request(collection).header("Depth", "0").header("Accept", "application/xml, text/xml")
                .method("PROPFIND", RequestBody.create(xml, XML)).build();
        try (Response response = HTTP.newCall(request).execute()) {
            if (response.code() != 207) throw new Rejected(response.code());
            if (response.body() == null) throw new Rejected(404);
            XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            parser.setInput(response.body().byteStream(), null);
            int typeDepth = -1;
            for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    if (DAV.equals(parser.getNamespace()) && "resourcetype".equals(parser.getName())) {
                        typeDepth = parser.getDepth();
                    } else if (typeDepth >= 0 && CALDAV.equals(parser.getNamespace())
                            && "calendar".equals(parser.getName())) {
                        return;
                    }
                } else if (event == XmlPullParser.END_TAG && parser.getDepth() == typeDepth) {
                    typeDepth = -1;
                }
            }
        } catch (XmlPullParserException malformed) {
            throw new Rejected(404);
        }
        throw new Rejected(404);
    }

    void addWalk(String recording, long start, long end) throws IOException {
        String id = UUID.nameUUIDFromBytes(recording.getBytes(StandardCharsets.UTF_8)).toString();
        String event = String.join("\r\n",
                "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//LocationTracker//Walks//EN",
                "BEGIN:VEVENT", "UID:" + id + "@locationtracker",
                "DTSTAMP:" + UTC.format(Instant.now()),
                "DTSTART:" + UTC.format(Instant.ofEpochMilli(start)),
                "DTEND:" + UTC.format(Instant.ofEpochMilli(end)),
                "SUMMARY:spazieren", "END:VEVENT", "END:VCALENDAR", "");
        Request request = request(collection.newBuilder().addPathSegment(id + ".ics").build())
                .header("If-None-Match", "*")
                .put(RequestBody.create(event, ICALENDAR)).build();
        try (Response response = HTTP.newCall(request).execute()) {
            // The same recording always uses this URL. A failed precondition means it was already saved.
            if (!response.isSuccessful() && response.code() != 412) throw new Rejected(response.code());
        }
    }

    private Request.Builder request(HttpUrl url) {
        return new Request.Builder().url(url).header("Authorization", authorization);
    }

    static final class Rejected extends IOException {
        final int status;

        Rejected(int status) {
            super("CalDAV HTTP status " + status);
            this.status = status;
        }

        boolean retryable() {
            return status >= 500 || status == 408 || status == 429;
        }
    }
}

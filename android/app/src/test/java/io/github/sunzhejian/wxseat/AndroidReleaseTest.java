package io.github.sunzhejian.wxseat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class AndroidReleaseTest {
    private JSONObject release(String version) throws org.json.JSONException {
        String hash = "a".repeat(64);
        AndroidRelease expected = new AndroidRelease(version, 120000, hash);
        JSONObject apk = new JSONObject()
                .put("name", "WechatSeatAssistant-v" + version + "-android.apk")
                .put("state", "uploaded").put("size", 120000).put("digest", "sha256:" + hash)
                .put("browser_download_url", expected.url());
        return new JSONObject().put("tag_name", "v" + version).put("prerelease", true)
                .put("assets", new JSONArray().put(apk));
    }

    @Test public void picksNewestAndroidPreviewNumericallyAcrossMixedReleases() throws Exception {
        JSONArray feed = new JSONArray()
                .put(release("1.0.0").put("assets", new JSONArray()))
                .put(release("0.11.0").put("draft", true))
                .put(release("0.10.0")).put(release("0.9.9"));
        assertEquals("0.10.0", AndroidRelease.latest(feed.toString()).version());
    }

    @Test public void skipsOtherSourcesIncompleteUploadsAndMissingChecksums() throws Exception {
        JSONArray feed = new JSONArray().put(release("0.6.0"));
        for (String field : new String[]{"browser_download_url", "digest", "state", "name"}) {
            JSONObject invalid = release("0.7.0");
            invalid.getJSONArray("assets").getJSONObject(0).put(field, "unexpected");
            feed.put(invalid);
        }
        assertEquals("0.6.0", AndroidRelease.latest(feed.toString()).version());
        assertThrows(IOException.class, () -> AndroidRelease.latest("[]"));
    }

    @Test public void rejectsMalformedVersionsAndDigests() {
        assertThrows(IllegalArgumentException.class, () -> new AndroidRelease("../0", 1, "a".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new AndroidRelease("0.6.0", 1, "xyz"));
        assertThrows(IllegalArgumentException.class, () -> new AndroidRelease("0.6.0", 0, "a".repeat(64)));
    }
}

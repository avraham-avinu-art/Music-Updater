package com.musicupdater.app;

import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One Drive folder identified by link, including folders shared with the selected account. Credentials belong to encrypted application settings, never this model. */
public final class DriveSource {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern FOLDER_PATH = Pattern.compile("/(?:drive/(?:u/[0-9]+/)?)?folders/([A-Za-z0-9_-]{10,200})/?");
    public final String id, url, name;
    public final boolean enabled;
    private final String folderId, resourceKey;

    public DriveSource(String url, String name, boolean enabled) {
        this.url = url == null ? "" : url.trim();
        this.name = name == null ? "" : name.trim();
        this.enabled = enabled;
        if (this.name.codePointCount(0, this.name.length()) > 80)
            throw new UserMessage.Input(AppText.drive_source_illegal_argument_exception);
        for (int offset = 0; offset < this.name.length();) {
            int codePoint = this.name.codePointAt(offset);
            if (Character.isISOControl(codePoint))
                throw new UserMessage.Input(AppText.drive_source_illegal_argument_exception_2);
            offset += Character.charCount(codePoint);
        }
        if (ID.matcher(this.url).matches()) {
            folderId = this.url;
            resourceKey = "";
        } else {
            try {
                if (this.url.length() > 4096) throw new IllegalArgumentException();
                URI address = new URI(this.url);
                if (!"https".equalsIgnoreCase(address.getScheme())
                        || !"drive.google.com".equalsIgnoreCase(address.getHost())
                        || address.getUserInfo() != null || (address.getPort() != -1 && address.getPort() != 443))
                    throw new IllegalArgumentException();
                Matcher folder = FOLDER_PATH.matcher(address.getRawPath());
                if (!folder.matches()) throw new IllegalArgumentException();
                String key = "";
                String query = address.getRawQuery();
                if (query != null) for (String parameter : query.split("&")) {
                    String[] pair = parameter.split("=", 2);
                    String field = URLDecoder.decode(pair[0], "UTF-8");
                    if ("resourcekey".equalsIgnoreCase(field)) {
                        String value = pair.length == 2 ? URLDecoder.decode(pair[1], "UTF-8") : "";
                        if (!ID.matcher(value).matches() || (!key.isEmpty() && !key.equals(value)))
                            throw new IllegalArgumentException();
                        key = value;
                    }
                    if ("key".equalsIgnoreCase(field) || "api_key".equalsIgnoreCase(field)
                            || "access_token".equalsIgnoreCase(field) || "authorization".equalsIgnoreCase(field))
                        throw new IllegalArgumentException();
                }
                folderId = folder.group(1);
                resourceKey = key;
            } catch (Exception invalid) {
                throw new UserMessage.Input(AppText.drive_source_illegal_argument_exception_3);
            }
        }
        id = "drive:" + folderId;
    }

    String folderId() { return folderId; }
    String resourceKey() { return resourceKey; }

    public static DriveSource fromJson(JSONObject value) {
        if (value == null) throw new UserMessage.Input(AppText.app_settings_apply_3);
        // Ignore supplied ids: aliases or edited JSON cannot create a second identity for one folder.
        return new DriveSource(value.optString("url", ""), value.optString("name", ""),
                value.optBoolean("enabled", true));
    }

    public JSONObject toJson() {
        try {
            return new JSONObject().put("id", id).put("url", url).put("name", name).put("enabled", enabled);
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}

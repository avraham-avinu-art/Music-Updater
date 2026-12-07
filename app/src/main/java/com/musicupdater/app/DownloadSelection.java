package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

/** A bounded, explicit set of opaque catalog ids; an invalid selection never means the full queue. */
public final class DownloadSelection {
    public static final int MAX_IDS = 5000;
    // SourceRepository permits four public sources of 50,000 and one Drive source of 5,000.
    static final int MAX_CATALOG_IDS = 205000;
    public static final int MAX_ID_CHARS = 256;
    public static final int MAX_PAYLOAD_CHARS = 1_400_000;
    private DownloadSelection() { }

    public static List<String> parse(JSONObject payload) {
        if (payload == null) throw invalid();
        String encoded = payload.toString();
        if (encoded == null || encoded.length() > MAX_PAYLOAD_CHARS)
            throw new UserMessage.Input(AppText.download_selection_illegal_argument_exception);
        JSONArray ids = payload.optJSONArray("ids");
        if (ids == null) throw invalid();
        checkCount(ids.length());
        List<String> values = new ArrayList<>(ids.length());
        for (int index = 0; index < ids.length(); index++) {
            Object value = ids.opt(index);
            if (!(value instanceof String)) throw invalid();
            values.add((String)value);
        }
        return validate(values);
    }

    public static List<String> validate(List<String> ids) {
        if(ids==null)throw invalid();
        checkCount(ids.size());
        return validatedIds(ids);
    }
    /** Internal DB-resolved selection, not an untrusted payload. */
    static List<String> validateCatalogSelection(List<String> ids){
        if(ids==null||ids.isEmpty())throw invalid();
        if(ids.size()>MAX_CATALOG_IDS)throw new UserMessage.Input("מספר תוצאות החיפוש חורג ממגבלת המאגר.");
        return validatedIds(ids);
    }
    private static List<String> validatedIds(List<String> ids) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        // Iterate as Object so even a malformed raw Java list fails with the same controlled error.
        for (Object value : ids) {
            if (!(value instanceof String)) throw invalid();
            String id = (String)value;
            if (id.isEmpty() || id.length() > MAX_ID_CHARS) throw invalid();
            boolean visible = false;
            for (int offset = 0; offset < id.length();) {
                int point = id.codePointAt(offset);
                if (Character.isISOControl(point)) throw invalid();
                if (!Character.isWhitespace(point) && !Character.isSpaceChar(point)) visible = true;
                offset += Character.charCount(point);
            }
            if (!visible) throw invalid();
            // Do not trim or rewrite an identity: a different spelling must not select another row.
            unique.add(id);
        }
        return Collections.unmodifiableList(new ArrayList<>(unique));
    }

    private static void checkCount(int count) {
        if (count == 0) throw new UserMessage.Input(AppText.download_selection_check_count);
        if (count > MAX_IDS) throw new UserMessage.Input(AppText.download_selection_check_count_2);
    }
    private static IllegalArgumentException invalid() {
        return new UserMessage.Input(AppText.download_selection_illegal_argument_exception_2);
    }
}

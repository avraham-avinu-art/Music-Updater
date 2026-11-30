package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public final class DownloadSelectionTest {
    @Test public void parsingDeduplicatesWithoutChangingRequestOrder() throws Exception {
        List<String> ids = DownloadSelection.parse(new JSONObject().put("ids", new JSONArray()
                .put("n:third").put("g:first").put("n:third").put("s:second")));
        assertEquals(Arrays.asList("n:third", "g:first", "s:second"), ids);
        assertThrows(UnsupportedOperationException.class, () -> ids.add("another"));
    }

    @Test public void validationCopiesCallerListBeforeDispatch() {
        List<String> mutable = new ArrayList<>(Arrays.asList("n:first", "n:second", "n:first"));
        List<String> accepted = DownloadSelection.validate(mutable);
        mutable.clear(); mutable.add("unrequested");
        assertEquals(Arrays.asList("n:first", "n:second"), accepted);
        assertThrows(UnsupportedOperationException.class, accepted::clear);
    }

    @Test public void idsAreOpaqueAndAreNotTrimmedOrInterpretedAsSql() throws Exception {
        List<String> ids = Arrays.asList(" n:exact ", "n:quote'\"", "id:עברית", "x') OR 1=1 --");
        assertEquals(ids, DownloadSelection.parse(new JSONObject().put("ids", new JSONArray(ids))));
    }

    @Test public void missingMalformedAndEmptyArraysNeverMeanDownloadEverything() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.parse(null));
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.parse(new JSONObject()));
        for (Object value : new Object[]{JSONObject.NULL, "n:first", true, 12, new JSONObject(), new JSONArray()})
            assertThrows(IllegalArgumentException.class, () -> DownloadSelection.parse(new JSONObject().put("ids", value)));
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.validate(null));
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.validate(Collections.emptyList()));
    }

    @Test public void malformedEntryRejectsTheEntireListInsteadOfDroppingIt() throws Exception {
        for (Object value : new Object[]{JSONObject.NULL, false, 12, 1.5, new JSONObject(), new JSONArray(), "", "  ", "\u00a0", "id\nother"}) {
            JSONArray ids = new JSONArray().put("n:otherwise-valid").put(value);
            assertThrows(IllegalArgumentException.class, () -> DownloadSelection.parse(new JSONObject().put("ids", ids)));
        }
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.validate(Arrays.asList("valid", null)));
    }

    @Test public void idCharacterLimitIsExact() throws Exception {
        String maximum = "x".repeat(DownloadSelection.MAX_ID_CHARS);
        assertEquals(Collections.singletonList(maximum), DownloadSelection.validate(Collections.singletonList(maximum)));
        assertThrows(IllegalArgumentException.class,
                () -> DownloadSelection.parse(new JSONObject().put("ids", new JSONArray().put(maximum + "x"))));
    }

    @Test public void maximumSelectionOfLongIdsSurvivesJsonWithoutTruncation() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < DownloadSelection.MAX_IDS; index++) {
            String prefix = String.format(java.util.Locale.ROOT, "%04d:", index);
            ids.add(prefix + "x".repeat(DownloadSelection.MAX_ID_CHARS - prefix.length()));
        }
        JSONObject payload = new JSONObject().put("ids", new JSONArray(ids));
        assertTrue(payload.toString().length() < DownloadSelection.MAX_PAYLOAD_CHARS);
        List<String> accepted = DownloadSelection.parse(new JSONObject(payload.toString()));
        assertEquals(DownloadSelection.MAX_IDS, accepted.size());
        assertEquals(ids.get(0), accepted.get(0));
        assertEquals(ids.get(ids.size() - 1), accepted.get(accepted.size() - 1));
    }

    @Test public void countLimitAppliesBeforeDeduplication() throws Exception {
        List<String> tooMany = Collections.nCopies(DownloadSelection.MAX_IDS + 1, "repeated-id");
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.validate(tooMany));
        assertThrows(IllegalArgumentException.class,
                () -> DownloadSelection.parse(new JSONObject().put("ids", new JSONArray(tooMany))));
    }

    @Test public void oversizedPayloadIsRejectedEvenWithAValidSmallIdList() throws Exception {
        JSONObject payload = new JSONObject().put("ids", new JSONArray().put("valid-id"))
                .put("extra", "x".repeat(DownloadSelection.MAX_PAYLOAD_CHARS));
        assertThrows(IllegalArgumentException.class, () -> DownloadSelection.parse(payload));
    }
}

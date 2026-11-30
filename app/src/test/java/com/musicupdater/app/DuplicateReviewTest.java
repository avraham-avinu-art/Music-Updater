package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

public final class DuplicateReviewTest {
    @Test public void onlyTheCurrentExplicitDecisionCanApproveAnAdditionalCopy() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> decision = executor.submit(() -> DuplicateReview.awaitDecision(comparison(), () -> false));
            JSONObject pending = pending(); String token = pending.getString("token");
            assertFalse(DuplicateReview.resolve("stale-token", "download"));
            assertFalse(DuplicateReview.resolve(token, "unknown"));
            assertFalse(decision.isDone());
            assertTrue(DuplicateReview.resolve(token, "download"));
            assertFalse(DuplicateReview.resolve(token, "download"));
            assertTrue(decision.get(2, TimeUnit.SECONDS));
            assertEquals(0, DuplicateReview.snapshot().length());
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); }
    }
    @Test public void skippingIsExplicitAndDisplayedMetadataCannotMutateThePendingDecision() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> decision = executor.submit(() -> DuplicateReview.awaitDecision(comparison(), () -> false));
            JSONObject pending = pending(); String token = pending.getString("token");
            pending.getJSONObject("song").put("title", "tampered");
            assertEquals("Requested song", DuplicateReview.snapshot().getJSONObject("song").getString("title"));
            assertTrue(DuplicateReview.resolve(token, "skip"));
            assertFalse(decision.get(2, TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); }
    }
    @Test public void cancellationEndsThePromptWithoutApprovingOrSkippingSilently() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(); ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> decision = executor.submit(() -> DuplicateReview.awaitDecision(comparison(), cancelled::get));
            String token = pending().getString("token"); cancelled.set(true);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> decision.get(2, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertFalse(DuplicateReview.resolve(token, "download"));
            assertEquals(0, DuplicateReview.snapshot().length());
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); }
    }
    private static JSONObject comparison() throws Exception {
        return new JSONObject().put("song", new JSONObject().put("title", "Requested song"))
                .put("existing", new JSONObject().put("name", "existing.m4a")).put("kind", "metadata");
    }
    private static JSONObject pending() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            JSONObject value = DuplicateReview.snapshot();
            if (value.has("token")) return value;
            Thread.sleep(5);
        }
        throw new AssertionError("The explicit review did not become available");
    }
}

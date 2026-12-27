package io.restfs.storage;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.restfs.support.JobLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class StorageLogTests {
    @Test void slowBrowseAndBatchLogsHidePathsAndRestoreContext(@TempDir Path root) {
        var storageLog = (Logger) LoggerFactory.getLogger(ManagedStorage.class);
        var jobLog = (Logger) LoggerFactory.getLogger(JobLog.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        storageLog.addAppender(events);
        jobLog.addAppender(events);
        try {
            try (var empty = new JobLog("empty")) { assertNotNull(MDC.get("jobRunId")); }
            assertTrue(events.list.isEmpty());
            try (var job = new JobLog("cleanup")) {
                var storage = new ManagedStorage(new LocalStorageProvider(root.toString()), new DirectoryCache(),
                        "private-instance", Duration.ZERO);
                try {
                    java.nio.file.Files.createDirectories(root.resolve("bucket"));
                    storage.browse("bucket", "", null, 10, false);
                } finally { storage.close(); }
                job.processed(2);
                job.failure(new StorageException("private-error"), true);
            }
            assertNull(MDC.get("jobRunId"));
            assertEquals(2, events.list.size());
            String slow = events.list.getFirst().getFormattedMessage();
            assertTrue(slow.contains("storage.slow backend=LOCAL"));
            assertTrue(slow.contains("operation=browse"));
            assertFalse(slow.contains("private-instance"));
            assertFalse(slow.contains(root.toString()));
            String batch = events.list.getLast().getFormattedMessage();
            assertTrue(batch.contains("processed=2 failed=1 retryPending=1"));
            assertFalse(batch.contains("private-error"));
        } catch (java.io.IOException e) {
            fail(e);
        } finally {
            storageLog.detachAppender(events);
            jobLog.detachAppender(events);
            events.stop();
        }
    }
}

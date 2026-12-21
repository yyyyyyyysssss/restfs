package io.restfs.api;

import io.restfs.storage.StorageException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.IOException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class StreamErrorTests {
    @RestController
    static class BrokenStream {
        @GetMapping("/timeout")
        void timeout(HttpServletResponse response) {
            response.setContentType("video/mp4");
            response.setHeader("Content-Range", "bytes 0-999/1000");
            throw new AsyncRequestTimeoutException();
        }

        @GetMapping("/playing")
        void playing(HttpServletResponse response) throws IOException {
            response.setStatus(206);
            response.setContentType("video/mp4");
            response.getOutputStream().write(42);
            response.flushBuffer();
            throw new AsyncRequestTimeoutException();
        }

        @GetMapping("/cancelled")
        void cancelled() throws IOException {
            throw new AsyncRequestNotUsableException("Client disconnected");
        }

        @GetMapping("/video")
        void video(HttpServletResponse response) throws IOException {
            response.setStatus(206);
            response.setContentType("video/mp4");
            response.setHeader("Content-Range", "bytes 0-999/1000");
            response.setContentLength(1000);
            response.getOutputStream().write(42);
            throw new StorageException("Storage read failed");
        }

        @GetMapping("/async")
        ResponseEntity<StreamingResponseBody> async() {
            return ResponseEntity.status(206).contentType(MediaType.parseMediaType("video/mp4"))
                    .header("Accept-Ranges", "bytes").contentLength(1000)
                    .body(out -> { throw new IOException("Read failed before first byte"); });
        }

        @GetMapping("/committed")
        void committed(HttpServletResponse response) throws IOException {
            response.setContentType("video/mp4");
            response.getOutputStream().write(42);
            response.flushBuffer();
            throw new IOException("Stream interrupted");
        }
    }

    @Test
    public void timeoutsOnlyWriteBeforeCommit() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new BrokenStream()).setControllerAdvice(new ErrorHandler()).build();
        mvc.perform(get("/playing")).andExpect(status().isPartialContent()).andExpect(content().bytes(new byte[]{42}));
        mvc.perform(get("/cancelled")).andExpect(content().bytes(new byte[0]));
        mvc.perform(get("/timeout").accept("video/mp4"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Content-Range"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("REQUEST_TIMEOUT"));
    }

    @Test
    public void handlesBufferedAndCommittedMedia() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new BrokenStream()).setControllerAdvice(new ErrorHandler()).build();
        mvc.perform(get("/video").accept("video/mp4"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Content-Range"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("BACKEND_UNAVAILABLE"));
        var async = mvc.perform(get("/async")).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(async)).andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        mvc.perform(get("/committed"))
                .andExpect(content().bytes(new byte[]{42}));
    }
}

package com.chernyugov.trading.controller;

import com.chernyugov.trading.dto.DashboardStateDto;
import com.chernyugov.trading.service.dashboard.DashboardService;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api")
public final class DashboardController {
    private static final int MAX_STREAMS = 8;
    private static final long UPDATE_MILLIS = 500;

    private final DashboardService dashboard;
    private final Semaphore subscriptions = new Semaphore(MAX_STREAMS);
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    public DashboardController(DashboardService dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping("/state")
    public DashboardStateDto getState(@RequestParam(name = "uid", required = false) String uid) {
        return dashboard.state(uid);
    }

    @GetMapping(path = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@RequestParam(name = "uid", required = false) String uid) {
        if (!subscriptions.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Открыто слишком много вкладок");
        }
        var emitter = new SseEmitter(0L);
        var ended = new AtomicBoolean();
        Runnable release = () -> {
            if (ended.compareAndSet(false, true)) {
                subscriptions.release();
            }
        };
        emitter.onCompletion(release);
        emitter.onTimeout(() -> {
            release.run();
            emitter.complete();
        });
        emitter.onError(error -> release.run());
        try {
            streams.execute(() -> publish(emitter, uid, ended, release));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            release.run();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Панель завершает работу");
        }
        return emitter;
    }

    private void publish(SseEmitter emitter, String uid, AtomicBoolean ended, Runnable release) {
        try {
            while (!ended.get()) {
                emitter.send(SseEmitter.event().data(dashboard.state(uid), MediaType.APPLICATION_JSON));
                Thread.sleep(UPDATE_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException ignored) {
            // The servlet container completes the request after the client disconnects.
        } catch (RuntimeException e) {
            emitter.completeWithError(e);
        } finally {
            release.run();
        }
    }

    @PreDestroy
    void stopStreams() {
        streams.shutdownNow();
    }
}

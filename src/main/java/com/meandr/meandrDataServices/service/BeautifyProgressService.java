/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package com.meandr.meandrDataServices.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 *
 * @author charlesmiller
 */
@Component
@Slf4j
public class BeautifyProgressService {

    public record State(String phase, int percent, long phaseStartedAt, long updatedAt) {}

    private final Map<String, State> states = new ConcurrentHashMap<>();

    /** Where a beautify request is. Percent never goes backwards. Logs how long each finished phase took. */
    public void update(String id, String phase, int percent) {
        if (id == null || id.isBlank()) return;
        long now = System.currentTimeMillis();
        int pct = Math.max(0, Math.min(100, percent));
        states.compute(id, (k, old) -> {
            if (old == null) return new State(phase, pct, now, now);
            int merged = Math.max(old.percent(), pct);
            if (!old.phase().equals(phase)) {
                log.info("beautify {} - '{}' took {} ms", k.substring(0, Math.min(8, k.length())), old.phase(), now - old.phaseStartedAt());
                return new State(phase, merged, now, now);
            }
            return new State(phase, merged, old.phaseStartedAt(), now);
        });
        if (states.size() > 200) {
            states.values().removeIf(s -> now - s.updatedAt() > 10 * 60_000L);
        }
    }

    public State get(String id) {
        return id == null ? null : states.get(id);
    }
}

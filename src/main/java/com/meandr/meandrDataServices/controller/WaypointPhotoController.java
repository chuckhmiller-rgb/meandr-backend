/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package com.meandr.meandrDataServices.controller;

import com.meandr.meandrDataServices.dto.WaypointPhotoDto;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.model.WaypointPhoto;
import com.meandr.meandrDataServices.repository.WaypointPhotoRepository;
import com.meandr.meandrDataServices.security.CurrentUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Timestamp;
import java.time.LocalDateTime;

import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 *
 * @author charlesmiller
 */
@CrossOrigin(origins = {
        "https://meandr-app.vercel.app",
        "https://miss-proarmy-nonfraternally.ngrok-free.dev",
        "http://localhost:5173"
})
@RestController
@RequestMapping("/api/v1/waypoint-photos")
@RequiredArgsConstructor
@Slf4j
public class WaypointPhotoController {

    private final WaypointPhotoRepository waypointPhotoRepository;
    // private LocalDateTime takenAt;

    private final CurrentUserResolver currentUserResolver;

    private static final int MAX_IMAGE_BASE64_CHARS = 8_000_000; // roughly 6 MB of image

    @PostMapping
    public ResponseEntity<?> savePhoto(@RequestBody WaypointPhotoDto dto,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);

        if (dto.getImageData() == null || dto.getImageData().length() > MAX_IMAGE_BASE64_CHARS) {
            return ResponseEntity.badRequest().body(Map.of("error", "Image missing or too large"));
        }
        try {
            byte[] imageData = Base64.getDecoder().decode(dto.getImageData());

            WaypointPhoto photo = WaypointPhoto.builder()
                    .userId(caller.getId())
                    .userName(caller.getUsername())
                    .routeId(dto.getRouteId())
                    .placeId(dto.getPlaceId())
                    .placeName(dto.getName())
                    .imageData(imageData)
                    .takenAt(LocalDateTime.now())
                    .notes(dto.getNotes())
                    .build();

            waypointPhotoRepository.save(photo);
            return ResponseEntity.ok(Map.of("success", true, "id", photo.getId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid image data"));
        } catch (Exception e) {
            log.error("Failed to save waypoint photo", e);
            return ResponseEntity.status(500).body(Map.of("error", "Could not save photo"));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deletePhoto(@PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);
        return waypointPhotoRepository.findById(id)
                .filter(p -> caller.getId().equals(p.getUserId()))
                .<ResponseEntity<?>>map(p -> {
                    waypointPhotoRepository.delete(p);
                    return ResponseEntity.ok(Map.of("success", true));
                })
                .orElse(ResponseEntity.notFound().build()); // same answer for "not yours" and "doesn't exist"
    }

    @DeleteMapping("/place/{placeId}")
    public ResponseEntity<?> deleteAllForPlace(@PathVariable String placeId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);
        List<WaypointPhoto> photos = waypointPhotoRepository.findByPlaceIdAndUserId(placeId, caller.getId());
        waypointPhotoRepository.deleteAll(photos);
        return ResponseEntity.ok(Map.of("success", true, "deleted", photos.size()));
    }

    @jakarta.annotation.PostConstruct
    public void init() {
        log.info("WaypointPhotoController loaded and ready");
    }

    

    @GetMapping("/{placeId}")
    public ResponseEntity<?> getPhotos(
            @PathVariable String placeId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);
        List<WaypointPhoto> photos = waypointPhotoRepository.findByPlaceIdAndUserId(placeId, caller.getId());
        List<Map<String, Object>> result = photos.stream().map(p -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", p.getId());
            m.put("placeId", p.getPlaceId());
            m.put("placeName", p.getPlaceName());
            m.put("imageData", Base64.getEncoder().encodeToString(p.getImageData()));
            m.put("takenAt", p.getTakenAt());
            m.put("userName", p.getUserName());
            m.put("notes", p.getNotes());
            return m;
        }).collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

   

    @GetMapping("/count/{placeId}")
    public ResponseEntity<?> countPhotos(
            @PathVariable String placeId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);
        long count = waypointPhotoRepository.countByPlaceIdAndUserId(placeId, caller.getId());
        return ResponseEntity.ok(Map.of("count", count));
    }
}

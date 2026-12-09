package com.bennieslab.portfolio.controller;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.bennieslab.portfolio.service.FileStorageService;

@RestController
@RequestMapping("/upload")
public class FileUploadController {

    private static final Set<String> ALLOWED_IMAGE_MIME_TYPES = Set.of(
            "image/jpeg",
            "image/png",
            "image/webp",
            "image/gif"
    );

    private static final Set<String> ALLOWED_IMAGE_EXTENSIONS = Set.of(
            ".jpg",
            ".jpeg",
            ".png",
            ".webp",
            ".gif"
    );

    @Autowired
    private FileStorageService fileStorageService;

    @PostMapping("/thumbnail")
    public ResponseEntity<?> uploadThumbnail(@RequestParam("file") MultipartFile file) {
        return handleImageUpload(file, FileStorageService.IMAGE_SUBDIRECTORY, "thumbnails");
    }

    @PostMapping("/image")
    public ResponseEntity<?> uploadContentImage(@RequestParam("file") MultipartFile file) {
        return handleImageUpload(file, FileStorageService.CONTENT_IMAGE_SUBDIRECTORY, "inline images");
    }

    private ResponseEntity<?> handleImageUpload(MultipartFile file, String subdirectory, String label) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "File cannot be empty."));
        }

        String originalFilename = file.getOriginalFilename();
        String lowerFilename = originalFilename != null ? originalFilename.toLowerCase(Locale.ROOT) : "";
        boolean validExtension = ALLOWED_IMAGE_EXTENSIONS.stream().anyMatch(lowerFilename::endsWith);

        String contentType = file.getContentType();
        boolean validMime = contentType != null && ALLOWED_IMAGE_MIME_TYPES.contains(contentType.toLowerCase(Locale.ROOT));

        if (!validExtension || !validMime) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message",
                    "Only valid image files (.jpg, .jpeg, .png, .webp, .gif) are accepted for " + label + "."
            ));
        }

        try {
            String fileUrl = fileStorageService.storeFile(file, subdirectory);
            return ResponseEntity.ok(Map.of(
                    "message", "File uploaded successfully!",
                    "fileUrl", fileUrl
            ));
        } catch (IOException ex) {
            return ResponseEntity.status(500).body(Map.of(
                    "message", "Could not upload file: " + ex.getMessage()
            ));
        }
    }

    /**
     * Accepts a 3D model asset (.glb or .gltf) and stores it under the
     * models/ prefix, separate from thumbnails/. Browsers report
     * inconsistent (or no) MIME type for these files, so validation is
     * done by file extension rather than content-type.
     */
    @PostMapping("/model")
    public ResponseEntity<?> uploadModel(@RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            Map<String, String> errorResponse = new HashMap<>();
            errorResponse.put("message", "File cannot be empty.");
            return ResponseEntity.badRequest().body(errorResponse);
        }

        String originalFilename = file.getOriginalFilename();
        String lowerFilename = originalFilename != null ? originalFilename.toLowerCase(Locale.ROOT) : "";

        if (!lowerFilename.endsWith(".glb") && !lowerFilename.endsWith(".gltf")) {
            Map<String, String> errorResponse = new HashMap<>();
            errorResponse.put("message", "Only .glb or .gltf files are accepted for 3D models.");
            return ResponseEntity.badRequest().body(errorResponse);
        }

        try {
            String fileUrl = fileStorageService.storeFile(file, FileStorageService.MODEL_SUBDIRECTORY);
            Map<String, String> response = new HashMap<>();
            response.put("message", "Model uploaded successfully!");
            response.put("fileUrl", fileUrl);
            return ResponseEntity.ok(response);
        } catch (IOException ex) {
            Map<String, String> errorResponse = new HashMap<>();
            errorResponse.put("message", "Could not upload model: " + ex.getMessage());
            return ResponseEntity.status(500).body(errorResponse);
        }
    }
}

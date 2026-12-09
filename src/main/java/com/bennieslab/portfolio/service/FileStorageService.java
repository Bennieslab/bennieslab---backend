package com.bennieslab.portfolio.service;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import com.bennieslab.portfolio.dto.MediaFileDto;
import com.bennieslab.portfolio.dto.MediaPageDto;

@Service
public class FileStorageService {

    @Value("${s3.endpoint-url}")
    private String endpointUrl;
    @Value("${s3.bucket-name}")
    private String bucketName;
    @Value("${aws.access-key-id}")
    private String accessKey;
    @Value("${aws.secret-access-key}")
    private String secretKey;

    public static final String IMAGE_SUBDIRECTORY = "thumbnails/";
    public static final String CONTENT_IMAGE_SUBDIRECTORY = "images/";
    public static final String MODEL_SUBDIRECTORY = "models/";

    private S3Client buildS3Client() {
        return S3Client.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create(endpointUrl))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .build();
    }

    private S3Presigner buildS3Presigner() {
        return S3Presigner.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create(endpointUrl))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .build();
    }

    /**
     * Stores a file under the default thumbnails/ prefix.
     * Kept for backward compatibility — existing callers (e.g. the
     * /upload/thumbnail endpoint) don't need to change.
     */
    public String storeFile(MultipartFile file) throws IOException {
        return storeFile(file, IMAGE_SUBDIRECTORY);
    }

    /**
     * Stores a file under the given key prefix (e.g. "thumbnails/", "models/").
     * There's nothing to provision ahead of time — B2/S3 is flat key-value
     * storage, so the "folder" is just implied by the key prefix and appears
     * the moment the first object with that prefix is written.
     */
    public String storeFile(MultipartFile file, String subdirectory) throws IOException {

        String uniqueFileName = subdirectory + generateSortableKeySuffix();

        try (S3Client s3Client = buildS3Client()) {

            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(bucketName)
                    .key(uniqueFileName)
                    .contentType(file.getContentType())
                    .cacheControl("public, max-age=31536000, immutable")
                    .build();

            s3Client.putObject(putObjectRequest, RequestBody.fromInputStream(file.getInputStream(), file.getSize()));

            return uniqueFileName;
        } catch (S3Exception e) {

            throw new IOException("Failed to upload file to Backblaze B2: " + e.getMessage(), e);
        }
    }

    /**
     * S3/B2's ListObjectsV2 only iterates keys in ascending order — there's
     * no "list by upload date" or "list descending" option. To make
     * paginated listing surface the newest uploads first anyway, the key
     * suffix leads with (Long.MAX_VALUE - currentTimeMillis), zero-padded
     * to a fixed width so it sorts correctly as a string. The smaller this
     * number is, the more recent the upload — so ascending key order
     * becomes descending chronological order, for free, with no extra
     * bucket metadata or database lookups needed.
     *
     * Files uploaded before this change used a plain UUID key and won't
     * retroactively sort correctly relative to newer ones — there's no
     * migration here, this only governs keys generated from now on.
     */
    private String generateSortableKeySuffix() {
        long descendingTimestamp = Long.MAX_VALUE - System.currentTimeMillis();
        return String.format("%019d-%s", descendingTimestamp, UUID.randomUUID());
    }

    public String getPresignedUrl(String fileKey) {
        if (fileKey == null || fileKey.isEmpty()) {
            return null; 
        }

        if (fileKey.startsWith("http://") || fileKey.startsWith("https://")) {
            return fileKey;
        }

        try (S3Presigner presigner = buildS3Presigner()) {
            return presignGetUrl(presigner, fileKey);
        } catch (S3Exception e) {
            System.err.println("Error generating pre-signed URL for key " + fileKey + ": " + e.getMessage());
            return null;
        }
    }

    private String presignGetUrl(S3Presigner presigner, String fileKey) {
        GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                .bucket(bucketName)
                .key(fileKey)
                .build();

        GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                .getObjectRequest(getObjectRequest)
                .signatureDuration(Duration.ofMinutes(10))
                .build();

        PresignedGetObjectRequest presignedRequest = presigner.presignGetObject(presignRequest);
        return presignedRequest.url().toString();
    }

    /**
     * Lists one page of files within a single category ("thumbnails" or
     * "models"), using S3's native prefix + maxKeys + continuationToken
     * support directly — no in-memory "list everything, then slice" step,
     * so cost scales with the page size requested, not with total bucket
     * contents. Admin-only: this method backs GET /media, which is not
     * whitelisted in SecurityConfig.
     * Throws IOException so callers can surface the failure instead of
     * silently receiving an empty page.
     */
    public MediaPageDto listFiles(String category, int limit, String continuationToken) throws IOException {
        String prefix = resolvePrefix(category);

        List<MediaFileDto> files = new ArrayList<>();
        String nextToken = null;

        try (S3Client s3Client = buildS3Client();
             S3Presigner presigner = buildS3Presigner()) {
            ListObjectsV2Request.Builder requestBuilder = ListObjectsV2Request.builder()
                    .bucket(bucketName)
                    .prefix(prefix)
                    .maxKeys(limit);

            if (continuationToken != null && !continuationToken.isBlank()) {
                requestBuilder.continuationToken(continuationToken);
            }

            ListObjectsV2Response response = s3Client.listObjectsV2(requestBuilder.build());

            for (S3Object object : response.contents()) {
                files.add(new MediaFileDto(
                        object.key(),
                        presignGetUrl(presigner, object.key()),
                        object.size(),
                        object.lastModified(),
                        category
                ));
            }

            if (Boolean.TRUE.equals(response.isTruncated())) {
                nextToken = response.nextContinuationToken();
            }
        } catch (S3Exception e) {
            throw new IOException("Failed to list '" + category + "' media: " + e.getMessage(), e);
        }

        return new MediaPageDto(files, nextToken, nextToken != null);
    }

    private String resolvePrefix(String category) {
        if ("models".equals(category)) return MODEL_SUBDIRECTORY;
        if ("thumbnails".equals(category)) return IMAGE_SUBDIRECTORY;
        if ("images".equals(category)) return CONTENT_IMAGE_SUBDIRECTORY;
        throw new IllegalArgumentException("Unknown media category: " + category);
    }

    /**
     * Permanently deletes an object by its storage key. The caller is
     * responsible for knowing whether anything still references this key —
     * this method has no awareness of which project/post/skill/model a
     * thumbnailUrl or modelFileKey might point to.
     */
    public void deleteFile(String key) throws IOException {
        try (S3Client s3Client = buildS3Client()) {
            s3Client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .build());
        } catch (S3Exception e) {
            throw new IOException("Failed to delete file from Backblaze B2: " + e.getMessage(), e);
        }
    }
}
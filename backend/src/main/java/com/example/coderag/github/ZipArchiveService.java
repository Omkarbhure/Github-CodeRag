package com.example.coderag.github;

import com.example.coderag.exception.GitHubApiException;
import com.example.coderag.exception.RepoTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import org.springframework.util.StringUtils;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Service
public class ZipArchiveService {

    private static final Logger log = LoggerFactory.getLogger(ZipArchiveService.class);

    static final int MAX_REDIRECT_DEPTH = 5;
    static final int DEFAULT_MAX_ZIP_ENTRIES = 20_000;
    static final long EXTRACTED_SIZE_MULTIPLIER = 5L;

    private final GitHubConfig gitHubConfig;

    public ZipArchiveService(GitHubConfig gitHubConfig) {
        this.gitHubConfig = gitHubConfig;
    }

    public Path downloadAndExtractRepository(String owner, String name, String commitSha, UUID repositoryId) {
        long maxSizeBytes = gitHubConfig.getMaxRepoSizeMb() * 1024 * 1024;
        long maxExtractedBytes = maxSizeBytes * EXTRACTED_SIZE_MULTIPLIER;
        Path targetDir = Paths.get(gitHubConfig.getRepoBasePath(), repositoryId.toString()).toAbsolutePath().normalize();

        try {
            Files.createDirectories(targetDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create storage directory for repository: " + targetDir, e);
        }

        Path tempZipFile = null;
        try {
            tempZipFile = Files.createTempFile("repo-" + repositoryId, ".zip");
            String downloadUrl = String.format("https://github.com/%s/%s/archive/%s.zip", owner, name, commitSha);
            log.info("Downloading repository archive from: {}", downloadUrl);

            downloadZipWithLimit(downloadUrl, tempZipFile, maxSizeBytes, 0);
            log.info("Repository zip downloaded successfully (size: {} bytes). Extracting...", Files.size(tempZipFile));

            extractZipSafely(tempZipFile, targetDir, maxExtractedBytes, DEFAULT_MAX_ZIP_ENTRIES);
            log.info("Repository extracted successfully to {}", targetDir);

            return targetDir;

        } catch (RepoTooLargeException | SecurityException e) {
            cleanUpDirectory(targetDir);
            throw e;
        } catch (Exception e) {
            cleanUpDirectory(targetDir);
            log.error("Failed to download or extract repository: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to download or extract repository: " + e.getMessage(), e);
        } finally {
            if (tempZipFile != null) {
                try {
                    Files.deleteIfExists(tempZipFile);
                } catch (IOException ignored) {}
            }
        }
    }

    static boolean shouldSendGitHubToken(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase();
        String host = uri.getHost().toLowerCase();
        return "https".equals(scheme) && ("github.com".equals(host) || "api.github.com".equals(host));
    }

    protected HttpURLConnection openConnection(URI uri) throws IOException {
        return (HttpURLConnection) uri.toURL().openConnection();
    }

    void downloadZipWithLimit(String downloadUrl, Path destination, long maxSizeBytes, int redirectDepth) throws IOException {
        if (redirectDepth > MAX_REDIRECT_DEPTH) {
            throw new GitHubApiException("Too many redirects while downloading repository archive", 502);
        }

        URI uri = URI.create(downloadUrl);
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new SecurityException("Refusing non-HTTPS repository archive URL: " + uri.getScheme());
        }

        HttpURLConnection connection = openConnection(uri);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("User-Agent", "GitHub-CodeRAG-Application");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);

        if (StringUtils.hasText(gitHubConfig.getToken()) && shouldSendGitHubToken(uri)) {
            connection.setRequestProperty("Authorization", "Bearer " + gitHubConfig.getToken().trim());
        }

        int responseCode = connection.getResponseCode();
        if (responseCode == HttpURLConnection.HTTP_MOVED_TEMP
                || responseCode == HttpURLConnection.HTTP_MOVED_PERM
                || responseCode == 303
                || responseCode == 307
                || responseCode == 308) {
            String redirectLocation = connection.getHeaderField("Location");
            connection.disconnect();
            if (!StringUtils.hasText(redirectLocation)) {
                throw new GitHubApiException("Redirect missing Location header", responseCode);
            }
            URI nextUri = uri.resolve(redirectLocation.trim());
            downloadZipWithLimit(nextUri.toString(), destination, maxSizeBytes, redirectDepth + 1);
            return;
        }

        // If GitHub rejects a stale/invalid token on a public repo, retry unauthenticated once
        if (responseCode == HttpURLConnection.HTTP_UNAUTHORIZED
                && StringUtils.hasText(gitHubConfig.getToken())
                && shouldSendGitHubToken(uri)) {
            connection.disconnect();
            log.warn("GitHub archive download returned 401 with configured token; retrying unauthenticated for {}", uri);
            retryDownloadWithoutToken(uri, destination, maxSizeBytes, redirectDepth);
            return;
        }

        if (responseCode != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new GitHubApiException("Failed to download repository archive from GitHub (HTTP " + responseCode + ")", responseCode);
        }

        streamToFile(connection, destination, maxSizeBytes);
    }

    private void retryDownloadWithoutToken(URI uri, Path destination, long maxSizeBytes, int redirectDepth) throws IOException {
        HttpURLConnection connection = openConnection(uri);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("User-Agent", "GitHub-CodeRAG-Application");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);

        int responseCode = connection.getResponseCode();
        if (responseCode == HttpURLConnection.HTTP_MOVED_TEMP
                || responseCode == HttpURLConnection.HTTP_MOVED_PERM
                || responseCode == 303
                || responseCode == 307
                || responseCode == 308) {
            String redirectLocation = connection.getHeaderField("Location");
            connection.disconnect();
            if (!StringUtils.hasText(redirectLocation)) {
                throw new GitHubApiException("Redirect missing Location header", responseCode);
            }
            URI nextUri = uri.resolve(redirectLocation.trim());
            if (!"https".equalsIgnoreCase(nextUri.getScheme())) {
                throw new SecurityException("Refusing non-HTTPS redirect: " + nextUri.getScheme());
            }
            if (redirectDepth + 1 > MAX_REDIRECT_DEPTH) {
                throw new GitHubApiException("Too many redirects while downloading repository archive", 502);
            }
            retryDownloadWithoutToken(nextUri, destination, maxSizeBytes, redirectDepth + 1);
            return;
        }

        if (responseCode != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new GitHubApiException("Failed to download repository archive from GitHub (HTTP " + responseCode + ")", responseCode);
        }

        streamToFile(connection, destination, maxSizeBytes);
    }

    private void streamToFile(HttpURLConnection connection, Path destination, long maxSizeBytes) throws IOException {
        try (InputStream in = new BufferedInputStream(connection.getInputStream());
             FileOutputStream out = new FileOutputStream(destination.toFile())) {

            byte[] buffer = new byte[8192];
            long totalBytesRead = 0;
            int bytesRead;

            while ((bytesRead = in.read(buffer)) != -1) {
                totalBytesRead += bytesRead;
                if (totalBytesRead > maxSizeBytes) {
                    throw new RepoTooLargeException(
                            String.format("Downloaded repository archive exceeds the %dMB limit (downloaded > %.2f MB)",
                                    gitHubConfig.getMaxRepoSizeMb(), (double) totalBytesRead / (1024 * 1024))
                    );
                }
                out.write(buffer, 0, bytesRead);
            }
        } finally {
            connection.disconnect();
        }
    }

    void extractZipSafely(Path zipFilePath, Path targetDir, long maxExtractedBytes, int maxEntries) throws IOException {
        String rootPrefix = null;
        long totalExtractedBytes = 0;
        int entryCount = 0;
        Path normalizedTarget = targetDir.toAbsolutePath().normalize();

        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipFilePath)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new RepoTooLargeException(
                            "Repository archive exceeds maximum allowed file entry count (" + maxEntries + ")"
                    );
                }

                String entryName = entry.getName().replace('\\', '/');

                // Determine root folder prefix added by GitHub (e.g. repo-name-sha/)
                if (rootPrefix == null) {
                    int slashIdx = entryName.indexOf('/');
                    if (slashIdx != -1) {
                        rootPrefix = entryName.substring(0, slashIdx + 1);
                    }
                }

                String relativePath = entryName;
                if (rootPrefix != null && entryName.startsWith(rootPrefix)) {
                    relativePath = entryName.substring(rootPrefix.length());
                }

                if (!StringUtils.hasText(relativePath)) {
                    zis.closeEntry();
                    continue;
                }

                Path resolvedPath = normalizedTarget.resolve(relativePath).normalize();

                // Zip Slip protection
                if (!resolvedPath.startsWith(normalizedTarget)) {
                    throw new SecurityException("Zip Slip vulnerability detected: " + entryName);
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(resolvedPath);
                } else {
                    if (resolvedPath.getParent() != null) {
                        Files.createDirectories(resolvedPath.getParent());
                    }
                    try (FileOutputStream fos = new FileOutputStream(resolvedPath.toFile())) {
                        byte[] buffer = new byte[8192];
                        int len;
                        while ((len = zis.read(buffer)) > 0) {
                            totalExtractedBytes += len;
                            if (totalExtractedBytes > maxExtractedBytes) {
                                throw new RepoTooLargeException(
                                        String.format("Extracted repository contents exceed the maximum limit (%.2f MB)",
                                                (double) maxExtractedBytes / (1024 * 1024))
                                );
                            }
                            fos.write(buffer, 0, len);
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    public void cleanUpDirectory(Path dir) {
        if (dir != null && Files.exists(dir)) {
            try {
                FileSystemUtils.deleteRecursively(dir);
            } catch (IOException e) {
                log.warn("Failed to clean up directory {}: {}", dir, e.getMessage());
            }
        }
    }
}

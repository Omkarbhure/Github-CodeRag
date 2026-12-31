package com.example.coderag.github;

import com.example.coderag.exception.GitHubApiException;
import com.example.coderag.exception.RepoTooLargeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZipArchiveServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void extractZipSafely_ShouldRejectZipBombExceedingDecompressedByteCap() throws IOException {
        Path zipPath = tempDir.resolve("bomb.zip");
        Path extractDir = tempDir.resolve("extracted-bomb");
        Files.createDirectories(extractDir);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("repo-sha/big.txt"));
            byte[] zeros = new byte[50_000];
            zos.write(zeros);
            zos.closeEntry();
        }

        GitHubConfig config = new GitHubConfig();
        ZipArchiveService service = new ZipArchiveService(config);

        assertThrows(RepoTooLargeException.class, () ->
                service.extractZipSafely(zipPath, extractDir, 10_000L, 100)
        );
    }

    @Test
    void extractZipSafely_ShouldRejectArchiveExceedingMaxEntryCount() throws IOException {
        Path zipPath = tempDir.resolve("many-entries.zip");
        Path extractDir = tempDir.resolve("extracted-many");
        Files.createDirectories(extractDir);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (int i = 0; i < 6; i++) {
                zos.putNextEntry(new ZipEntry("repo-sha/f" + i + ".txt"));
                zos.write("x".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }

        ZipArchiveService service = new ZipArchiveService(new GitHubConfig());

        assertThrows(RepoTooLargeException.class, () ->
                service.extractZipSafely(zipPath, extractDir, 100_000L, 5)
        );
    }

    @Test
    void shouldSendGitHubToken_OnlyForGitHubHttpsHosts() {
        assertTrue(ZipArchiveService.shouldSendGitHubToken(URI.create("https://github.com/owner/repo/archive/sha.zip")));
        assertTrue(ZipArchiveService.shouldSendGitHubToken(URI.create("https://api.github.com/repos/owner/repo")));
        assertFalse(ZipArchiveService.shouldSendGitHubToken(URI.create("http://github.com/owner/repo")));
        assertFalse(ZipArchiveService.shouldSendGitHubToken(URI.create("https://codeload.github.com/owner/repo/zip/sha")));
        assertFalse(ZipArchiveService.shouldSendGitHubToken(URI.create("https://evil.example.com/archive.zip")));
    }

    @Test
    void downloadZipWithLimit_ShouldStripAuthHeaderOnCrossHostRedirect() throws IOException {
        GitHubConfig config = new GitHubConfig();
        ReflectionTestUtils.setField(config, "token", "ghp_secret_test_token");
        ReflectionTestUtils.setField(config, "maxRepoSizeMb", 1L);

        Map<String, String> capturedAuthHeaders = new HashMap<>();
        Path dest = tempDir.resolve("out.zip");

        ZipArchiveService service = new ZipArchiveService(config) {
            @Override
            protected HttpURLConnection openConnection(URI uri) {
                return new HttpURLConnection(toUrlUnchecked(uri)) {
                    private final Map<String, String> reqHeaders = new HashMap<>();

                    @Override
                    public void setRequestProperty(String key, String value) {
                        reqHeaders.put(key, value);
                    }

                    @Override
                    public int getResponseCode() {
                        capturedAuthHeaders.put(uri.getHost(), reqHeaders.get("Authorization"));
                        if ("github.com".equals(uri.getHost())) {
                            return HTTP_MOVED_TEMP;
                        }
                        return HTTP_OK;
                    }

                    @Override
                    public String getHeaderField(String name) {
                        if ("Location".equalsIgnoreCase(name) && "github.com".equals(uri.getHost())) {
                            return "https://codeload.github.com/owner/repo/zip/sha";
                        }
                        return null;
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream("zipdata".getBytes(StandardCharsets.UTF_8));
                    }

                    @Override
                    public void disconnect() {}

                    @Override
                    public boolean usingProxy() { return false; }

                    @Override
                    public void connect() {}
                };
            }
        };

        service.downloadZipWithLimit("https://github.com/owner/repo/archive/sha.zip", dest, 1024 * 1024, 0);

        assertEquals("Bearer ghp_secret_test_token", capturedAuthHeaders.get("github.com"));
        assertNull(capturedAuthHeaders.get("codeload.github.com"));
    }

    @Test
    void downloadZipWithLimit_ShouldStopAfterMaxRedirectDepth() {
        GitHubConfig config = new GitHubConfig();
        Path dest = tempDir.resolve("loop.zip");

        ZipArchiveService service = new ZipArchiveService(config) {
            @Override
            protected HttpURLConnection openConnection(URI uri) {
                return new HttpURLConnection(toUrlUnchecked(uri)) {
                    @Override public int getResponseCode() { return HTTP_MOVED_TEMP; }
                    @Override public String getHeaderField(String name) { return "Location".equalsIgnoreCase(name) ? "https://github.com/loop" : null; }
                    @Override public void disconnect() {}
                    @Override public boolean usingProxy() { return false; }
                    @Override public void connect() {}
                };
            }
        };

        assertThrows(GitHubApiException.class, () ->
                service.downloadZipWithLimit("https://github.com/loop", dest, 1024, 0)
        );
    }

    private static java.net.URL toUrlUnchecked(URI uri) {
        try {
            return uri.toURL();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}

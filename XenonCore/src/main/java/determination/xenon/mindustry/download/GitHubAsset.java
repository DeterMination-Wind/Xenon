/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.mindustry.download;

import com.google.gson.annotations.SerializedName;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * One downloadable file attached to a {@link GitHubRelease}.
 * <p>Field shape mirrors GitHub's REST {@code release_asset} object;
 * Gson populates it directly from the JSON returned by
 * {@code /repos/{owner}/{repo}/releases}.</p>
 */
public final class GitHubAsset {
    private static final String SHA256_PREFIX = "sha256:";
    private static final int SHA256_HEX_LENGTH = 64;

    @SerializedName("name")
    private String name;

    @SerializedName("size")
    private long size;

    /** GitHub's binary download URL ({@code browser_download_url}). */
    @SerializedName("browser_download_url")
    private String downloadUrl;

    @SerializedName("content_type")
    private String contentType;

    /** Native GitHub asset digest (e.g. {@code sha256:<64-hex>}), if present. */
    @SerializedName("digest")
    private @Nullable String digest;

    public GitHubAsset() {
    }

    public GitHubAsset(String name, long size, String downloadUrl, String contentType) {
        this(name, size, downloadUrl, contentType, null);
    }

    public GitHubAsset(String name, long size, String downloadUrl, String contentType,
                       @Nullable String digest) {
        this.name = name;
        this.size = size;
        this.downloadUrl = downloadUrl;
        this.contentType = contentType;
        this.digest = digest;
    }

    public String getName() { return name; }

    public long getSize() { return size; }

    public String getDownloadUrl() { return downloadUrl; }

    public String getContentType() { return contentType; }

    public @Nullable String getDigest() { return digest; }

    /**
     * Returns the normalized lowercase 64-character SHA-256 hex digest from
     * {@link #getDigest()}, or {@code null} if absent or malformed.
     */
    public @Nullable String getSha256Hex() {
        return parseSha256Digest(digest);
    }

    /**
     * Parses a GitHub release asset digest string of the form
     * {@code sha256:<64-hex-chars>} into lowercase hex, or returns {@code null}.
     */
    public static @Nullable String parseSha256Digest(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() != SHA256_PREFIX.length() + SHA256_HEX_LENGTH) {
            return null;
        }
        if (!trimmed.regionMatches(true, 0, SHA256_PREFIX, 0, SHA256_PREFIX.length())) {
            return null;
        }
        String hex = trimmed.substring(SHA256_PREFIX.length()).toLowerCase(Locale.ROOT);
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!isHex) {
                return null;
            }
        }
        return hex;
    }

    @Override
    public String toString() {
        return "GitHubAsset{" + name + ", " + size + " bytes, " + downloadUrl + '}';
    }
}

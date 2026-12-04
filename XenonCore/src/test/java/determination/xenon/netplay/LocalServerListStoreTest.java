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
package determination.xenon.netplay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import determination.xenon.netplay.LocalServerListStore.HostPort;
import determination.xenon.netplay.LocalServerListStore.LoadResult;
import determination.xenon.netplay.LocalServerListStore.ServerEntry;
import determination.xenon.netplay.LocalServerListStore.Status;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests [LocalServerListStore] parsing, CRUD, unknown-field preservation, and edge cases.
@NotNullByDefault
public final class LocalServerListStoreTest {

    /// A missing file reports `Status.MISSING` with no entries.
    @Test
    public void missingFileReportsMissingStatus(@TempDir Path tempDir) throws IOException {
        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        LoadResult result = store.load();

        assertEquals(Status.MISSING, result.status());
        assertTrue(result.entries().isEmpty());
    }

    /// A blank or whitespace-only file reports `Status.EMPTY` and can be added to.
    @Test
    public void emptyFileReportsEmptyStatusAndAllowsAdd(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve(LocalServerListStore.FILE_NAME);
        Files.writeString(file, "   \n\t  ", StandardCharsets.UTF_8);

        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        LoadResult initial = store.load();
        assertEquals(Status.EMPTY, initial.status());
        assertTrue(initial.entries().isEmpty());

        ServerEntry added = store.add("Private Coop", "10.0.0.5", 6567);
        assertEquals("Private Coop", added.name());
        assertEquals("10.0.0.5:6567", added.formattedAddress());

        LoadResult reloaded = store.load();
        assertEquals(Status.OK, reloaded.status());
        assertEquals(1, reloaded.entries().size());
        assertEquals("Private Coop", reloaded.entries().get(0).name());
        assertEquals("10.0.0.5", reloaded.entries().get(0).host());
        assertEquals(6567, reloaded.entries().get(0).port());
    }

    /// Corrupt JSON reports `Status.CORRUPT` and refuses mutations so user data is not destroyed.
    @Test
    public void corruptFileReportsCorruptAndRefusesMutation(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve(LocalServerListStore.FILE_NAME);
        String broken = "[{\"name\": \"Oops\", ";
        Files.writeString(file, broken, StandardCharsets.UTF_8);

        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        LoadResult result = store.load();
        assertEquals(Status.CORRUPT, result.status());
        assertNotNull(result.errorMessage());
        assertTrue(result.entries().isEmpty());

        assertThrows(IOException.class, () -> store.add("Test", "127.0.0.1", 6567));
        assertEquals(broken, Files.readString(file, StandardCharsets.UTF_8));
    }

    /// Non-array / non-servers root JSON is treated as `Status.CORRUPT`.
    @Test
    public void unexpectedRootObjectReportsCorrupt(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve(LocalServerListStore.FILE_NAME);
        Files.writeString(file, "{\"unrelated\": 123}", StandardCharsets.UTF_8);

        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        assertEquals(Status.CORRUPT, store.load().status());
    }

    /// Editing an entry preserves unknown fields, key order, and other entries verbatim.
    @Test
    public void preservesUnknownFieldsAndOrderOnUpdateAndRemove(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve(LocalServerListStore.FILE_NAME);
        String original = """
                [
                  {
                    "customBefore": 42,
                    "name": "Alpha",
                    "address": "alpha.example.com:6567",
                    "pinned": true,
                    "meta": {"region": "sg", "tags": ["pvp", "v8"]}
                  },
                  {
                    "name": "Beta",
                    "ip": "192.168.1.20",
                    "port": 7000,
                    "extraFlag": "keep-me"
                  },
                  {
                    "name": "Gamma",
                    "address": ["g1.example.com:6567", "g2.example.com:6568"],
                    "note": "multi-addr"
                  }
                ]
                """;
        Files.writeString(file, original, StandardCharsets.UTF_8);

        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        LoadResult loaded = store.load();
        assertEquals(Status.OK, loaded.status());
        assertEquals(3, loaded.entries().size());
        assertEquals("alpha.example.com", loaded.entries().get(0).host());
        assertEquals(6567, loaded.entries().get(0).port());
        assertEquals("192.168.1.20", loaded.entries().get(1).host());
        assertEquals(7000, loaded.entries().get(1).port());
        assertEquals("g1.example.com", loaded.entries().get(2).host());

        // Update first entry (address string schema)
        store.update(0, "Alpha Renamed", "alpha2.example.com", 6568);
        // Update second entry (ip + port schema)
        store.update(1, "Beta Renamed", "192.168.1.21", 7001);
        // Update third entry (address array schema)
        store.update(2, "Gamma Renamed", "g1-new.example.com", 6569);

        JsonArray afterUpdate = JsonParser.parseString(
                Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray();
        assertEquals(3, afterUpdate.size());

        JsonObject first = afterUpdate.get(0).getAsJsonObject();
        assertEquals(List.of("customBefore", "name", "address", "pinned", "meta"),
                List.copyOf(first.keySet()));
        assertEquals(42, first.get("customBefore").getAsInt());
        assertEquals("Alpha Renamed", first.get("name").getAsString());
        assertEquals("alpha2.example.com:6568", first.get("address").getAsString());
        assertTrue(first.get("pinned").getAsBoolean());
        assertEquals("sg", first.getAsJsonObject("meta").get("region").getAsString());

        JsonObject second = afterUpdate.get(1).getAsJsonObject();
        assertEquals(List.of("name", "ip", "port", "extraFlag"),
                List.copyOf(second.keySet()));
        assertEquals("Beta Renamed", second.get("name").getAsString());
        assertEquals("192.168.1.21", second.get("ip").getAsString());
        assertEquals(7001, second.get("port").getAsInt());
        assertEquals("keep-me", second.get("extraFlag").getAsString());

        JsonObject third = afterUpdate.get(2).getAsJsonObject();
        JsonArray thirdAddrs = third.getAsJsonArray("address");
        assertEquals(2, thirdAddrs.size());
        assertEquals("g1-new.example.com:6569", thirdAddrs.get(0).getAsString());
        assertEquals("g2.example.com:6568", thirdAddrs.get(1).getAsString());
        assertEquals("multi-addr", third.get("note").getAsString());

        // Remove middle entry
        store.remove(1);
        LoadResult afterRemove = store.load();
        assertEquals(2, afterRemove.entries().size());
        assertEquals("Alpha Renamed", afterRemove.entries().get(0).name());
        assertEquals("Gamma Renamed", afterRemove.entries().get(1).name());
    }

    /// Top-level wrapper objects (`{"version": 2, "servers": [...]}`) preserve
    /// their wrapper fields across add/update/remove.
    @Test
    public void preservesWrapperObjectStructure(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve(LocalServerListStore.FILE_NAME);
        String wrapped = """
                {
                  "schemaVersion": 2,
                  "servers": [
                    {"name": "Home", "address": "home.lan:6567", "fav": true}
                  ],
                  "updatedBy": "mindustryx"
                }
                """;
        Files.writeString(file, wrapped, StandardCharsets.UTF_8);

        LocalServerListStore store = LocalServerListStore.forDataDir(tempDir);
        store.add("Work", "work.lan", 6568);

        JsonObject root = JsonParser.parseString(
                Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(List.of("schemaVersion", "servers", "updatedBy"),
                List.copyOf(root.keySet()));
        assertEquals(2, root.get("schemaVersion").getAsInt());
        assertEquals("mindustryx", root.get("updatedBy").getAsString());
        assertEquals(2, root.getAsJsonArray("servers").size());
        assertTrue(root.getAsJsonArray("servers").get(0).getAsJsonObject().get("fav").getAsBoolean());
    }

    /// Address parsing handles host:port, bare host, bracketed IPv6, and rejects bad ports.
    @Test
    public void parsesAndFormatsAddresses() {
        HostPort hp1 = LocalServerListStore.parseAddress("play.example.com:7777", 6567);
        assertEquals("play.example.com", hp1.host());
        assertEquals(7777, hp1.port());

        HostPort hp2 = LocalServerListStore.parseAddress("play.example.com", 6567);
        assertEquals("play.example.com", hp2.host());
        assertEquals(6567, hp2.port());

        HostPort ipv6 = LocalServerListStore.parseAddress("[2001:db8::1]:6568", 6567);
        assertEquals("2001:db8::1", ipv6.host());
        assertEquals(6568, ipv6.port());
        assertEquals("[2001:db8::1]:6568", LocalServerListStore.formatAddress(ipv6.host(), ipv6.port()));

        assertThrows(IllegalArgumentException.class,
                () -> LocalServerListStore.parseAddress("example.com:99999", 6567));
        assertThrows(IllegalArgumentException.class,
                () -> LocalServerListStore.parseAddress("   ", 6567));
    }

    @Test
    void parseAddressRejectsEmptyHostAndWhitespace() {
        assertThrows(IllegalArgumentException.class,
                () -> LocalServerListStore.parseAddress(":6567", LocalServerListStore.DEFAULT_PORT));
        assertThrows(IllegalArgumentException.class,
                () -> LocalServerListStore.parseAddress("play example.com:6567", LocalServerListStore.DEFAULT_PORT));
        assertThrows(IllegalArgumentException.class,
                () -> LocalServerListStore.parseAddress("play.example.com\n:6567", LocalServerListStore.DEFAULT_PORT));
    }
}

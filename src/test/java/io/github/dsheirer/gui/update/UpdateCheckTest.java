/*
 * *****************************************************************************
 * Copyright (C) 2014-2026 Dennis Sheirer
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
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.gui.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests for the update check's release parsing and version comparison.
 */
class UpdateCheckTest
{
    private static final String RELEASES = """
        [
          {"tag_name": "pluto-v0.2.0", "draft": true, "html_url": "https://github.com/KC9oXP/sdrtrunk/releases/tag/pluto-v0.2.0", "assets": []},
          {"tag_name": "pluto-v0.1.1", "draft": false, "html_url": "https://github.com/KC9oXP/sdrtrunk/releases/tag/pluto-v0.1.1",
           "assets": [{"name": "sdrtrunk-pluto-0.1.1-linux-x86_64.zip", "browser_download_url": "https://github.com/KC9oXP/sdrtrunk/releases/download/pluto-v0.1.1/sdrtrunk-pluto-0.1.1-linux-x86_64.zip"},
                      {"name": "sdrtrunk-pluto-0.1.1-windows-x86_64.zip", "browser_download_url": "https://github.com/KC9oXP/sdrtrunk/releases/download/pluto-v0.1.1/sdrtrunk-pluto-0.1.1-windows-x86_64.zip"}]},
          {"tag_name": "pluto-v0.1.0", "draft": false, "html_url": "https://github.com/KC9oXP/sdrtrunk/releases/tag/pluto-v0.1.0", "assets": []},
          {"tag_name": "pluto-20261129-6ca3cc7", "draft": false, "html_url": "https://github.com/KC9oXP/sdrtrunk/releases/tag/x", "assets": []},
          {"tag_name": "v0.9.9", "draft": false, "html_url": "https://github.com/KC9oXP/sdrtrunk/releases/tag/v0.9.9", "assets": []}
        ]
        """;

    @Test
    void newestPublishedPlutoReleaseIsFound()
    {
        UpdateCheck.Newest newest = UpdateCheck.findNewest(RELEASES, true);

        assertEquals("pluto-v0.1.1", newest.tag());
        assertArrayEquals(new int[]{0, 1, 1}, newest.version());
        assertEquals("sdrtrunk-pluto-0.1.1-windows-x86_64.zip", newest.assetName());
        assertEquals("https://github.com/KC9oXP/sdrtrunk/releases/tag/pluto-v0.1.1", newest.pageUrl());
    }

    @Test
    void noReleasesGivesNull()
    {
        assertNull(UpdateCheck.findNewest("[]", true));
    }

    @Test
    void versionsAreParsedAndCompared()
    {
        assertArrayEquals(new int[]{0, 1, 0}, UpdateCheck.parse("pluto-0.1.0"));
        assertArrayEquals(new int[]{1, 12, 3}, UpdateCheck.parse("pluto-v1.12.3"));
        assertNull(UpdateCheck.parse("unknown"));
        assertNull(UpdateCheck.parse(null));
        assertTrue(UpdateCheck.compare(new int[]{0, 10, 0}, new int[]{0, 9, 9}) > 0);
        assertEquals(0, UpdateCheck.compare(new int[]{1, 2, 3}, new int[]{1, 2, 3}));
    }

    @Test
    void onlyThisRepositoryIsTrusted()
    {
        assertTrue(UpdateCheck.isTrusted("https://github.com/KC9oXP/sdrtrunk/releases/tag/pluto-v0.1.0"));
        assertFalse(UpdateCheck.isTrusted("https://github.com/someone/sdrtrunk/releases/tag/pluto-v0.1.0"));
        assertFalse(UpdateCheck.isTrusted("http://github.com/KC9oXP/sdrtrunk/releases"));
        assertFalse(UpdateCheck.isTrusted("https://example.com/KC9oXP/sdrtrunk/x"));
        assertFalse(UpdateCheck.isTrusted(null));
    }
}

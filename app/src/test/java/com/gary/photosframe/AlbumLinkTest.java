package com.gary.photosframe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

public class AlbumLinkTest {
    @Test public void findsTheLinkInSharedText() {
        assertEquals("https://photos.app.goo.gl/AbCdEfGh12345678", AlbumLink.find("Spain 2024 https://photos.app.goo.gl/AbCdEfGh12345678 "));
        assertEquals("https://photos.google.com/share/AF1Qab-c_d?key=xY_z-1", AlbumLink.find("see https://photos.google.com/share/AF1Qab-c_d?key=xY_z-1&foo"));
        assertNull(AlbumLink.find("https://youtube.com/watch?v=abc"));
        assertNull(AlbumLink.find(null));
    }

    /** Live: reads a real shared album. Run with -DalbumLink=https://photos.app.goo.gl/… (skipped otherwise). */
    @Test public void readsAWholeRealAlbum() throws Exception {
        String url = System.getProperty("albumLink");
        Assume.assumeTrue(url != null && !url.isEmpty());
        AlbumLink.Listing l = AlbumLink.list(url);
        System.out.println("title=" + l.title + " total=" + l.total + " photos=" + l.photos.size() + " videos=" + l.videos);
        Set<String> ids = new HashSet<>();
        for (AlbumLink.Item it : l.photos) {
            assertTrue(ids.add(it.id));
            assertTrue(it.url.startsWith("https://lh3.googleusercontent.com/"));
            assertTrue(it.w > 0 && it.h > 0);
            assertTrue(it.taken > 946684800L);   // after 2000
        }
        assertNotNull(l.title);
        assertEquals(l.total, l.photos.size() + l.videos);
        AlbumLink.Item first = l.photos.get(0);
        System.out.println("first: " + first.w + "x" + first.h + " taken(local s)=" + first.taken);
    }
}

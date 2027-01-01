package dev.autotether.car;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class PhoneBookTest {
    static String key(int n) { return String.format("%064x", n); }

    @Test public void aSecondPhone_keepsTheFirst() {
        PhoneBook b = new PhoneBook("");
        assertTrue(b.add(key(1), 1000, "AA:00", "Mine"));
        assertTrue(b.add(key(2), 2000, "BB:00", "Mother's"));
        b = new PhoneBook(b.text());
        assertEquals(Arrays.asList(key(1), key(2)), b.keys());
        assertEquals("Mine", b.list().get(0).name);
        assertEquals("BB:00", b.list().get(1).address);
        assertEquals(2000, b.list().get(1).pairedAt);
    }

    @Test public void theSamePhoneAgain_replacesItsEarlierPairingOnly() {
        PhoneBook b = new PhoneBook("");
        b.add(key(1), 1000, "AA:00", "Mine");
        b.add(key(2), 2000, "BB:00", "Other");
        b.add(key(3), 3000, "aa:00", "Mine");
        assertEquals(Arrays.asList(key(2), key(3)), b.keys());
    }

    @Test public void pairedOverWifi_noAddress_nobodyIsReplaced() {
        PhoneBook b = new PhoneBook("");
        b.add(key(1), 1000, null, null);
        b.add(key(2), 2000, null, null);
        assertEquals(2, b.keys().size());
        assertTrue("its name, once it calls", b.met(key(2), 2001, "BB:00", "Other"));
        assertFalse("nothing new", b.met(key(2), 2002, "BB:00", "Other"));
        assertEquals("Other", b.find(key(2)).name);
        assertEquals(2, b.keys().size());
        b.add(key(3), 3000, null, null);
        assertTrue(b.met(key(3), 3001, "BB:00", "Other"));
        assertEquals("the same phone, paired twice: its old pairing goes", Arrays.asList(key(1), key(3)), b.keys());
    }

    @Test public void full_theOneUnusedLongestGoes() {
        PhoneBook b = new PhoneBook("");
        for (int i = 1; i <= PhoneBook.MAX; i++) b.add(key(i), i, null, null);
        b.met(key(1), 90_000_000, null, null);
        b.add(key(99), 90_000_001, null, null);
        assertEquals(PhoneBook.MAX, b.keys().size());
        assertNotNull(b.find(key(1)));
        assertNull(b.find(key(2)));
        assertNotNull(b.find(key(99)));
    }

    @Test public void notAKey_andBrokenText() {
        PhoneBook b = new PhoneBook("x\ty\n" + key(1) + "\tnot-a-number\t0\t\t\n\n");
        assertTrue(b.keys().isEmpty());
        assertFalse(b.add("", 1, null, null));
        b.add(key(1), 1, "A\tA", "two\nlines");
        assertEquals("two lines", new PhoneBook(b.text()).list().get(0).name);
        assertTrue(b.remove(key(1)));
        assertFalse(b.remove(key(1)));
        assertEquals(Collections.emptyList(), b.keys());
    }
}

package dev.autotether.car;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.security.SecureRandom;

import org.junit.Test;

/** Pairing with six digits (Pake, the same file as the phone app's): the shared test vector, and what must fail. */
public class PakeTest {
    @Test public void theGroup() {
        assertEquals(2048, Pake.P.bitLength());
        assertTrue(Pake.P.isProbablePrime(40) && Pake.Q.isProbablePrime(40));
        assertEquals(BigInteger.ONE, Pake.G.modPow(Pake.Q, Pake.P));
        assertEquals(BigInteger.ONE, Pake.M.modPow(Pake.Q, Pake.P));
        assertEquals(BigInteger.ONE, Pake.N.modPow(Pake.Q, Pake.P));
    }

    /** README, "Test vectors"; the phone app's desk test has the same (and it was worked out in Python too). */
    @Test public void theVector() {
        Pake car = new Pake(true, "482913", new BigInteger("a6b378906b77603386905cd105786be22d45f16679f5c96883cdbbb91a1a17a1", 16));
        Pake phone = new Pake(false, "482913", new BigInteger("786b1f87f6e27e817458d6f1e9a67b0927c59e2aca917b0defefc0a758ca6df5", 16));
        assertTrue(car.share().startsWith("595050d86e35ea43576347b616b40c02"));
        assertTrue(phone.share().startsWith("0b56f6bc68f697fbc028b8f09a4364b7"));
        Pake.Result c = car.finish(phone.share()), p = phone.finish(car.share());
        assertEquals("f7b23ea64a6b0ed29e353f51301257e5cc624ca4de6a111d4f2546562f6a939b", c.key);
        assertEquals(c.key, p.key);
        assertEquals("9946772222d376d0c0044c520984287f1a468e6e79df807d9f3e0ccb00c6d432", c.mine);
        assertEquals("108b1d7cc875e7adcf6c96cac30ce2f372be5b0b4d57ffa6ce45147733a1f2d2", p.mine);
        assertTrue(c.confirms(p.mine) && p.confirms(c.mine));
        assertTrue(Contract.normalize(c.key) != null);
    }

    @Test public void otherDigitsDoNotAgree() {
        SecureRandom r = new SecureRandom();
        Pake car = new Pake(true, "111111", r), phone = new Pake(false, "111112", r);
        Pake.Result c = car.finish(phone.share()), p = phone.finish(car.share());
        assertFalse(c.key.equals(p.key));
        assertFalse(c.confirms(p.mine));
    }

    @Test public void sharesOutsideTheGroupRefused() {
        Pake car = new Pake(true, "111111", new SecureRandom());
        assertNull(car.finish(String.format("%0512x", 1)));
        assertNull(car.finish(Pake.P.subtract(BigInteger.ONE).toString(16)));
        assertNull(car.finish("12"));
        assertNull(car.finish(null));
    }

    @Test(expected = IllegalArgumentException.class)
    public void sixDigitsOnly() { new Pake(true, "12345", new SecureRandom()); }
}

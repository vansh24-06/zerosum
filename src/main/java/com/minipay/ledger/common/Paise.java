package com.minipay.ledger.common;

/**
 * Money is stored and computed as a {@code long} count of paise (1 rupee = 100 paise).
 * Never use double/float for money: 0.1 + 0.2 != 0.3 in binary floating point.
 * A long holds up to ~9.2 * 10^18 paise (~92 lakh crore crore rupees), plenty.
 */
public final class Paise {
    private Paise() {}

    /** Formats paise for display only, e.g. 12345 -> "₹123.45", -5 -> "-₹0.05". */
    public static String format(long paise) {
        String sign = paise < 0 ? "-" : "";
        long abs = Math.abs(paise);
        return "%s₹%d.%02d".formatted(sign, abs / 100, abs % 100);
    }
}

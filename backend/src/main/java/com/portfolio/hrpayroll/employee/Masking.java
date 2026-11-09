package com.portfolio.hrpayroll.employee;

/** Only the Admin ever receives a full identity number. Everyone else gets the last four digits. */
final class Masking {
    private Masking() {}

    static String identityNumber(String twelveDigits) {
        if (twelveDigits == null || twelveDigits.length() < 4) {
            return "********";
        }
        return "********" + twelveDigits.substring(twelveDigits.length() - 4);
    }
}

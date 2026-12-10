package com.intrafleettech.codec;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** IMEI validation and the opening handshake (2-byte length, then the IMEI as ASCII digits). */
public final class Imei {

    public static final byte ACCEPT = 0x01;
    public static final byte REJECT = 0x00;

    private Imei() {
    }

    /** True for 15 digits whose last digit is a valid Luhn check digit. */
    public static boolean isValid(String imei) {
        if (imei == null || imei.length() != 15) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 15; i++) {
            char c = imei.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            int digit = c - '0';
            // Double every second digit counting from the right, excluding the check digit.
            if (i % 2 == 1) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }

    /** Appends a Luhn check digit to 14 digits. */
    public static String withCheckDigit(String fourteenDigits) {
        if (fourteenDigits.length() != 14 || !fourteenDigits.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException("Need 14 digits");
        }
        for (int check = 0; check <= 9; check++) {
            String candidate = fourteenDigits + check;
            if (isValid(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("unreachable");
    }

    public static byte[] encodeHandshake(String imei) {
        byte[] digits = imei.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(2 + digits.length).putShort((short) digits.length).put(digits).array();
    }
}

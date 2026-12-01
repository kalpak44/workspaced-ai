package io.github.kalpak44.workspacedai.agenthub.control;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Instant;

final class Ulids {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

  private Ulids() {}

  static String next(Instant now) {
    var bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    long millis = now.toEpochMilli();
    for (int i = 5; i >= 0; i--) {
      bytes[i] = (byte) millis;
      millis >>>= 8;
    }
    var number = new BigInteger(1, bytes);
    var result = new char[26];
    for (int i = 25; i >= 0; i--) {
      result[i] = ALPHABET.charAt(number.intValue() & 31);
      number = number.shiftRight(5);
    }
    return new String(result);
  }
}

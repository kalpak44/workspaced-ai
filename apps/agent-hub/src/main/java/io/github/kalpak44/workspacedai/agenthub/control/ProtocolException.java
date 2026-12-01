package io.github.kalpak44.workspacedai.agenthub.control;

/** A bounded, sanitized wire failure; never includes input contents. */
public final class ProtocolException extends RuntimeException {
  private final int closeCode;
  private final String code;
  private final String replyTo;
  private final boolean silent;

  public ProtocolException(int closeCode, String code, String replyTo, boolean silent) {
    super(code);
    this.closeCode = closeCode;
    this.code = code;
    this.replyTo = replyTo;
    this.silent = silent;
  }

  public int closeCode() {
    return closeCode;
  }

  public String code() {
    return code;
  }

  public String replyTo() {
    return replyTo;
  }

  public boolean silent() {
    return silent;
  }
}

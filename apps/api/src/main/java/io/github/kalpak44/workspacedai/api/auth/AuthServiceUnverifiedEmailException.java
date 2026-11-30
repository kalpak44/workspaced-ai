package io.github.kalpak44.workspacedai.api.auth;

/** An account is only made for an address Auth0 has verified, since the app mails it. */
public class AuthServiceUnverifiedEmailException extends RuntimeException {

  AuthServiceUnverifiedEmailException() {
    super("the email address is not verified");
  }
}

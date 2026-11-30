package io.github.kalpak44.workspacedai.api.auth;

/**
 * @param created whether this sign-in made the account, which the app greets
 */
public record AuthServiceSignIn(TokenService.Token token, String email, boolean created) {}

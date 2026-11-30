package io.github.kalpak44.workspacedai.api.auth;

import java.util.UUID;

interface AiUsageRepositoryDispatch {

  UUID getId();

  String getProvider();

  String getAnchor();

  boolean getAfterAnchor();

  boolean getAccepted();
}

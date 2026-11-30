package io.github.kalpak44.workspacedai.api.auth;

import java.util.*;

record AiUsageDispatch(UUID id, String provider, String anchor, boolean after, boolean accepted) {}

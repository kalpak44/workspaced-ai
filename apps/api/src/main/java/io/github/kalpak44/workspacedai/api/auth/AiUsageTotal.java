package io.github.kalpak44.workspacedai.api.auth;

import java.math.BigDecimal;
import java.util.*;

public record AiUsageTotal(
    UUID workspaceId,
    String workspaceName,
    UUID connectorId,
    String provider,
    String model,
    long steps,
    BigDecimal input,
    BigDecimal output,
    BigDecimal reasoning,
    BigDecimal cacheRead,
    BigDecimal cacheWrite) {}

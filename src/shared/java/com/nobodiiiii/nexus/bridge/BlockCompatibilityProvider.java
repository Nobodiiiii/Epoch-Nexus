package com.nobodiiiii.nexus.bridge;

import java.util.List;

/** Register with META-INF/services/com.nobodiiiii.nexus.bridge.BlockCompatibilityProvider. */
public interface BlockCompatibilityProvider {
    List<CompatibilityRules.Rule> rules();
}

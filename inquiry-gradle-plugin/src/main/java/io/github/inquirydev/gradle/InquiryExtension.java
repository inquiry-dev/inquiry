package io.github.inquirydev.gradle;

import org.gradle.api.provider.MapProperty;

public abstract class InquiryExtension {
    public enum Distribution {
        PLAY,
        NON_PLAY
    }

    /** Distribution declarations keyed by the full Android variant name. */
    public abstract MapProperty<String, Distribution> getDistribution();
}

package io.github.inquirydev.gradle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "Validates the current variant and has no output files")
public abstract class CheckInquiryDependencies extends DefaultTask {
    private static final String GROUP = "io.github.inquiry-dev";
    private static final String NATIVE = "inquiry-native";
    private static final String SCREENSHOT = "inquiry-ui-screenshot";
    private static final Set<String> NON_PLAY_MODULES = Set.of("inquiry-ui-operation", SCREENSHOT);
    private static final List<String> NATIVE_ABIS = List.of("arm64-v8a", "x86_64");
    private static final Map<String, Integer> MIN_SDKS = Map.of(
            "inquiry-core", 26,
            NATIVE, 26,
            "inquiry-model-openai", 26,
            "inquiry-model-anthropic", 26,
            "inquiry-ui-operation", 30,
            SCREENSHOT, 30);

    @Input public abstract Property<String> getVariantName();
    @Input public abstract Property<InquiryExtension.Distribution> getDistribution();
    @Input public abstract Property<Integer> getMinimumSdk();
    @Input public abstract Property<String> getPluginVersion();
    @Input public abstract SetProperty<String> getPackagingAbis();
    @Input public abstract SetProperty<String> getRequestedAbis();
    @Internal public abstract Property<ResolutionResult> getCompileGraph();
    @Internal public abstract Property<ResolutionResult> getRuntimeGraph();

    @TaskAction
    public void check() {
        var runtime = resolvedModules(getRuntimeGraph().get()).toList();
        var modules = Stream.concat(resolvedModules(getCompileGraph().get()), runtime.stream())
                .distinct()
                .sorted(java.util.Comparator.comparing(ModuleVersionIdentifier::toString))
                .toList();
        var problems = new ArrayList<String>();
        var pluginVersion = getPluginVersion().get();
        var minSdk = getMinimumSdk().get();
        var unsupportedAbis = new TreeSet<>(getRequestedAbis().get());
        unsupportedAbis.removeAll(NATIVE_ABIS);

        for (var module : modules) {
            var name = module.getName();
            if (!module.getVersion().equals(pluginVersion)) {
                problems.add(module + " resolves to a different version than "
                        + GROUP + ":inquiry-gradle-plugin:" + pluginVersion + "; all Inquiry components must match");
            }
            if (NON_PLAY_MODULES.contains(name)
                    && getDistribution().get() != InquiryExtension.Distribution.NON_PLAY) {
                problems.add(module + " requires explicit NON_PLAY distribution");
            }
            var requiredSdk = MIN_SDKS.get(name);
            if (requiredSdk != null && minSdk < requiredSdk) {
                problems.add(module + " requires minSdk " + requiredSdk + " but the variant has minSdk " + minSdk);
            }
            if (NATIVE.equals(name) && !unsupportedAbis.isEmpty()) {
                problems.add(module + " does not support ABI " + unsupportedAbis + "; supported ABIs are " + NATIVE_ABIS);
            }
        }
        // The bundled OCR runtime also supplies 32-bit libraries. With no packaging
        // filter, those ABIs can be selected on a device even though the bridge is absent.
        if (getPackagingAbis().get().isEmpty()) {
            var runtimeNames = runtime.stream().map(ModuleVersionIdentifier::getName).toList();
            if (runtimeNames.contains(NATIVE) && runtimeNames.contains(SCREENSHOT)) {
                problems.add(NATIVE + " with " + SCREENSHOT + " requires explicit ndk.abiFilters limited to "
                        + NATIVE_ABIS + "; bundled OCR libraries otherwise add ABIs without the native bridge");
            }
        }
        if (!problems.isEmpty()) {
            throw new GradleException("Inquiry dependency check for " + getVariantName().get() + " failed.\n"
                    + "Resolved Inquiry components: " + modules + "\n - " + String.join("\n - ", problems));
        }
    }

    private static Stream<ModuleVersionIdentifier> resolvedModules(ResolutionResult graph) {
        var root = graph.getRootComponent().get().getId();
        return graph.getAllComponents().stream()
                .filter(component -> !root.equals(component.getId()))
                .map(component -> component.getModuleVersion())
                .filter(module -> module != null && GROUP.equals(module.getGroup()));
    }
}

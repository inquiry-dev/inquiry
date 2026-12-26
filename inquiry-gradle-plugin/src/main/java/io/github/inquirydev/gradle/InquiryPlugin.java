package io.github.inquirydev.gradle;

import com.android.build.api.artifact.SingleArtifact;
import com.android.build.api.dsl.ApplicationExtension;
import com.android.build.api.variant.ApplicationAndroidComponentsExtension;
import com.android.build.api.variant.ApplicationVariant;
import com.android.build.api.variant.FilterConfiguration.FilterType;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

public final class InquiryPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        var inquiry = project.getExtensions().create("inquiry", InquiryExtension.class);
        var version = pluginVersion();
        project.getPluginManager().withPlugin("com.android.application", ignored -> {
            var android = project.getExtensions().getByType(ApplicationExtension.class);
            var components = project.getExtensions().getByType(ApplicationAndroidComponentsExtension.class);
            components.onVariants(components.selector().all(), (Action<ApplicationVariant>) variant -> {
                var distribution = inquiry.getDistribution().getting(variant.getName())
                        .getOrElse(InquiryExtension.Distribution.PLAY);
                if (distribution == InquiryExtension.Distribution.NON_PLAY) {
                    variant.getManifestPlaceholders().put("inquiryDistribution", distribution.name());
                }
                var packagingAbis = ndkAbis(android, variant);
                var checkName = variant.computeTaskName("check", "InquiryDependencies");
                var policy = project.getTasks().register(
                        packagingAbis.isEmpty() ? variant.computeTaskName("check", "InquiryComponents") : checkName,
                        CheckInquiryDependencies.class, task -> {
                            task.setGroup("verification");
                            task.setDescription("Checks Inquiry dependencies for " + variant.getName());
                            task.getVariantName().set(variant.getName());
                            task.getDistribution().set(distribution);
                            task.getMinimumSdk().set(variant.getMinSdk().getApiLevel());
                            task.getPluginVersion().set(version);
                            task.getCompileGraph().set(variant.getCompileConfiguration().getIncoming().getResolutionResult());
                            task.getRuntimeGraph().set(variant.getRuntimeConfiguration().getIncoming().getResolutionResult());
                            task.getPackagingAbis().set(packagingAbis);
                            task.getRequestedAbis().addAll(task.getPackagingAbis());
                            for (var output : variant.getOutputs()) {
                                var splitAbis = output.getFilters().stream()
                                        .filter(filter -> filter.getFilterType() == FilterType.ABI)
                                        .map(filter -> filter.getIdentifier())
                                        .toList();
                                task.getRequestedAbis().addAll(output.getEnabled()
                                        .map(enabled -> enabled ? splitAbis : Set.of()));
                            }
                            var nativeBuild = variant.getExternalNativeBuild();
                            if (nativeBuild != null) {
                                task.getRequestedAbis().addAll(nativeBuild.getAbiFilters().orElse(Set.of()));
                            }
                        });
                variant.getLifecycleTasks().registerPreBuild(policy);
                if (packagingAbis.isEmpty()) {
                    // The merge depends on preBuild. Check its output separately so that we see
                    // JNI exclusions, local libraries and transitive AARs without a task cycle.
                    var check = project.getTasks().register(checkName, CheckInquiryNativeLibraries.class, task -> {
                        task.setGroup("verification");
                        task.setDescription("Checks Inquiry dependencies and native libraries for " + variant.getName());
                        task.dependsOn(policy);
                        task.getVariantName().set(variant.getName());
                        task.getRuntimeGraph().set(variant.getRuntimeConfiguration().getIncoming().getResolutionResult());
                        task.getLibraries().from(variant.getArtifacts().get(SingleArtifact.MERGED_NATIVE_LIBS.INSTANCE));
                    });
                    var merge = variant.computeTaskName("merge", "NativeLibs");
                    project.getTasks().configureEach(task -> {
                        if (task.getName().equals(merge)) task.finalizedBy(check);
                    });
                }
            });
        });
    }

    private static Set<String> ndkAbis(ApplicationExtension android, ApplicationVariant variant) {
        // AGP combines NDK filters from the default config, selected flavors and build type.
        var abis = new LinkedHashSet<>(android.getDefaultConfig().getNdk().getAbiFilters());
        for (var flavor : variant.getProductFlavors()) {
            abis.addAll(android.getProductFlavors().getByName(flavor.getSecond()).getNdk().getAbiFilters());
        }
        if (variant.getBuildType() != null) {
            abis.addAll(android.getBuildTypes().getByName(variant.getBuildType()).getNdk().getAbiFilters());
        }
        return abis;
    }

    private static String pluginVersion() {
        try (var resource = InquiryPlugin.class.getResourceAsStream("version.properties")) {
            if (resource == null) {
                throw new GradleException("Inquiry Gradle plugin version metadata is missing");
            }
            var metadata = new Properties();
            metadata.load(resource);
            return metadata.getProperty("version");
        } catch (IOException exception) {
            throw new GradleException("Cannot read the Inquiry Gradle plugin version", exception);
        }
    }
}

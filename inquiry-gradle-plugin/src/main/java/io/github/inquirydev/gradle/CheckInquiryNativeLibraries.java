package io.github.inquirydev.gradle;

import java.util.TreeSet;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "Validates merged JNI libraries and has no output files")
public abstract class CheckInquiryNativeLibraries extends DefaultTask {
    @Input public abstract Property<String> getVariantName();
    @Internal public abstract Property<ResolutionResult> getRuntimeGraph();
    @InputFiles @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getLibraries();

    @TaskAction
    public void check() {
        var bridge = CheckInquiryDependencies.runtimeBridge(getRuntimeGraph().get());
        if (bridge.isEmpty()) return;

        var unsupported = new TreeSet<String>();
        var libraries = getLibraries().getAsFileTree().matching(pattern -> pattern.include("lib/*/*.so"));
        for (var library : libraries) {
            var abi = library.getParentFile().getName();
            if (!CheckInquiryDependencies.NATIVE_ABIS.contains(abi)) {
                unsupported.add(abi + "/" + library.getName());
            }
        }
        if (!unsupported.isEmpty()) {
            throw new GradleException("Inquiry dependency check for " + getVariantName().get() + " failed.\n"
                    + bridge + " requires explicit ndk.abiFilters limited to " + CheckInquiryDependencies.NATIVE_ABIS
                    + "; these libraries add ABIs without the native bridge: " + unsupported);
        }
    }
}

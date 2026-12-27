import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

val qemuRuntime = providers.gradleProperty("hakiosQemuRuntime").map { file(it) }
val userspaceRuntime = providers.gradleProperty("hakiosUserspaceRuntime").map { file(it) }
val windowProtocol = JsonSlurper().parse(rootProject.file("../../tools/userspace/protocol.json")) as Map<*, *>
val metalRuntime = providers.gradleProperty("hakiosMetalRuntime").map { file(it) }
val metalLibraries = listOf("libreims_vgpu", "libreims_vgpu_compile", "libhakios_metal_host", "libhakios_metal_check")
val guestGpuRegistry = providers.gradleProperty("hakiosGuestGpuRegistry").map { file(it) }
val guestTiming = providers.gradleProperty("hakiosGuestTiming").map { it.toBoolean() }.orElse(false)
val apkLatency = providers.gradleProperty("hakiosApkLatency").map { it.toBoolean() }.orElse(false)
val guestCpuCap = providers.gradleProperty("hakiosGuestCpuCap").map { it.toInt().also { cap -> require(cap in 2..8) } }.orElse(4)
val qemuAssets = layout.buildDirectory.dir("generated/qemuAssets")
val qemuLibraries = layout.buildDirectory.dir("generated/qemuLibraries")
val scanoutLibraries = if (qemuRuntime.isPresent) qemuLibraries else layout.buildDirectory.dir("generated/scanoutLibraries")
val qemuRuntimeLibraries = layout.buildDirectory.dir("generated/qemuRuntimeLibraries")

android {
    namespace = "com.hakios.vm"
    compileSdk = 35
    ndkVersion = "26.1.10909125"
    buildFeatures.buildConfig = true
    defaultConfig {
        applicationId = "com.hakios.vm"
        testInstrumentationRunner = "com.hakios.vm.LayerReplayTest"
        minSdk = 31
        targetSdk = 34
        versionCode = 4
        versionName = "0.4"
        buildConfigField("boolean", "GUEST_GPU", (qemuRuntime.isPresent && guestGpuRegistry.isPresent).toString())
        buildConfigField("boolean", "USERSPACE", userspaceRuntime.isPresent.toString())
        for (name in listOf("Format", "Input", "Defaults")) {
            val version = windowProtocol["window$name"] as String
            buildConfigField("String", "WINDOW_${name.uppercase()}", "\"$version\"")
        }
        buildConfigField("boolean", "METAL_HOST", metalRuntime.isPresent.toString())
        buildConfigField("boolean", "METAL_GUEST", (qemuRuntime.isPresent &&
            metalRuntime.orNull?.resolve("assets/reims/guest.bin")?.isFile == true).toString())
        buildConfigField("boolean", "METAL_BOARD", (qemuRuntime.isPresent &&
            metalRuntime.orNull?.resolve("assets/reims/springboard.bin")?.isFile == true).toString())
        buildConfigField("boolean", "APK_LATENCY", apkLatency.get().toString())
        buildConfigField("int", "GUEST_CPU_CAP", guestCpuCap.get().toString())
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    for (name in listOf("test", "androidTest")) sourceSets.getByName(name).java.srcDir("src/sharedTest/java")
    metalRuntime.orNull?.resolve("androidTestAssets")?.takeIf { it.isDirectory }?.let {
        sourceSets.getByName("androidTest").assets.srcDir(it)
    }
    sourceSets.getByName("main") {
        assets.setSrcDirs(listOf(layout.buildDirectory.dir("generated/avfAssets")))
        java.exclude("**/HakiosHost.java")
        jniLibs.setSrcDirs(emptyList<String>())
        if (qemuRuntime.isPresent || metalRuntime.isPresent) jniLibs.srcDir(scanoutLibraries)
        userspaceRuntime.orNull?.let { runtime ->
            for (asset in listOf("index.json", "probe", "HakiOSWindow.dylib", "Atlas.ipa", "Orbit.ipa", "LICENSE", "ios16.patch"))
                require(runtime.resolve("assets/userspace/$asset").isFile) { "Missing userspace asset $asset" }
            require(runtime.resolve("jniLibs/arm64-v8a/libhakios_userspace.so").isFile)
            val index = JsonSlurper().parse(runtime.resolve("assets/userspace/index.json")) as Map<*, *>
            val kernel = JsonSlurper().parse(rootProject.file("../../tools/userspace/ikernel.json")) as Map<*, *>
            for ((key, version) in windowProtocol.entries + kernel.entries) {
                require(index[key] == version) {
                    "Incompatible userspace runtime at $runtime: $key must be $version, got ${index[key]}. " +
                        "Rebuild with tools/userspace/build.py and update -PhakiosUserspaceRuntime."
                }
            }
            require(runtime.resolve("assets/userspace/ios16.patch").readBytes().contentEquals(
                rootProject.file("../../tools/userspace/ios16.patch").readBytes())) {
                "Outdated iOS 16.5 patch in $runtime. Rebuild with tools/userspace/build.py."
            }
            jniLibs.srcDir(runtime.resolve("jniLibs"))
            assets.srcDir(runtime.resolve("assets"))
        }
        metalRuntime.orNull?.let { runtime ->
            val libraries = runtime.resolve("jniLibs/arm64-v8a")
            for (library in metalLibraries) {
                require(libraries.resolve("$library.so").isFile) { "Missing $library.so in $libraries" }
            }
            require(runtime.resolve("assets/reims/check.metallib").isFile) { "Missing Metal test shader" }
            jniLibs.srcDir(runtime.resolve("jniLibs"))
            assets.srcDir(runtime.resolve("assets"))
        }
        qemuRuntime.orNull?.let { runtime ->
            assets.srcDir(runtime.resolve("assets"))
            assets.srcDir(qemuAssets)
            jniLibs.srcDir(qemuRuntimeLibraries)
        }
    }
    packaging.jniLibs.useLegacyPackaging = true
    if (userspaceRuntime.isPresent) packaging.jniLibs.keepDebugSymbols.add("**/libhakios_userspace.so")
    if (metalRuntime.isPresent) {
        packaging.jniLibs.keepDebugSymbols.addAll(metalLibraries.map { "**/$it.so" })
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

val bootstubSources = rootProject.file("../../xnuloader/bootstub")
val bootstubWorkDir = layout.buildDirectory.dir("intermediates/avfBootstub")
val bootstubAssets = layout.buildDirectory.dir("generated/avfAssets")
val buildAvfBootstub by tasks.registering(Exec::class) {
    inputs.files(fileTree(bootstubSources) {
        include("avf.c", "build.sh", "head.S", "link.ld")
    })
    inputs.property("ndkVersion", android.ndkVersion)
    outputs.file(bootstubAssets.map { it.file("avf-probe.bin") })
    doFirst {
        val llvm = androidComponents.sdkComponents.sdkDirectory.get().asFile
            .resolve("ndk/${android.ndkVersion}/toolchains/llvm/prebuilt")
            .listFiles()
            .orEmpty()
            .single { it.resolve("bin/clang").isFile }
            .resolve("bin")
        environment("OUT", bootstubWorkDir.get().asFile)
        environment("BOOTSTUB_CC", llvm.resolve("clang"))
        environment("BOOTSTUB_LD", llvm.resolve("ld.lld"))
        environment("BOOTSTUB_SOURCE", "avf.c")
        commandLine("bash", bootstubSources.resolve("build.sh"))
    }
    doLast {
        val output = bootstubAssets.get().file("avf-probe.bin").asFile
        output.parentFile.mkdirs()
        bootstubWorkDir.get().file("bootstub.bin").asFile.copyTo(output, overwrite = true)
    }
}


val prepareQemuAssets = qemuRuntime.orNull?.let {
    val repo = rootProject.file("../..")
    val output = qemuAssets.get().dir("qemu").asFile
    val loader = repo.resolve("xnuloader")
    val kernel = repo.resolve("prebuilt/mach.development.bcm2837")
    val iosKernel = providers.gradleProperty("hakiosQemuKernel").map { file(it) }.getOrElse(
        repo.resolve("xnu-src/xnu-8796.121.2/BUILD/obj/DEVELOPMENT_ARM64_BCM2837/mach.development.bcm2837"))
    val hello = repo.resolve("prebuilt/userland/hello")
    val packer = repo.resolve("xnuloader/mkpayload.py")
    val bootstrapRoot = providers.gradleProperty("hakiosQemuRoot")
        .map { file(it) }.getOrElse(repo.resolve("userland/root"))
    val diskBoot = repo.resolve("userland/build-disk-boot.sh")
    val graphicsRegistry = guestGpuRegistry.orNull
    tasks.register<Exec>("prepareQemuAssets") {
        inputs.files(kernel, iosKernel, hello, packer, diskBoot,
            repo.resolve("tools/apfs/mkapfs.py"), repo.resolve("userland/src/disk_stage0.c"),
            repo.resolve("userland/src/init.c"), repo.resolve("userland/src/var_store.c"),
            repo.resolve("userland/src/apk_wifi_settings.m"), repo.resolve("xnu/files/bsd/sys/hakios.apkgpu.h"),
            repo.resolve("userland/src/net_test.m"), repo.resolve("userland/src/apk_network.c"),
            repo.resolve("userland/src/apk_ipa.h"), repo.resolve("userland/src/apk_ipa.c"), repo.resolve("userland/src/apk_install.m"),
            repo.resolve("userland/src/apk_install.h"), repo.resolve("userland/src/apk_install.entitlements"),
            repo.resolve("userland/src/hello_dyn.c"), repo.resolve("userland/src/inject_media.c"),
            repo.resolve("userland/src/camera_device.c"), repo.resolve("userland/src/camera_isp.c"),
            repo.resolve("userland/src/camera_isp.h"),
            repo.resolve("userland/src/inject.c"), repo.resolve("userland/src/inject_mcm.c"), repo.resolve("userland/src/inject_sb.c"),
            repo.resolve("userland/src/inject_ls.c"), repo.resolve("userland/src/hakios.gl.h"),
            repo.resolve("userland/src/hakios.input.h"))
        if (graphicsRegistry != null) {
            inputs.files(graphicsRegistry, repo.resolve("userland/mkvulkan.py"), repo.resolve("userland/mkeagl.py"),
                repo.resolve("userland/src/eagl.c"), repo.resolve("userland/src/eagl_slots.txt"),
                repo.resolve("userland/src/vulkan_gl.c"), repo.resolve("userland/src/hakios.gl.h"))
        }
        inputs.property("guestGpuEnabled", graphicsRegistry != null)
        inputs.property("guestTiming", guestTiming)
        inputs.property("apkLatency", apkLatency)
        inputs.property("guestCpuCap", guestCpuCap)
        inputs.files(fileTree(loader) {
            include("build.sh", "efi.h", "identity.h", "im4p.py", "loader.c", "mkidentity.py", "mkidentity.sh",
                "bootstub/hkgpu.h")
        })
        inputs.property("ndkVersion", android.ndkVersion)
        inputs.dir(repo.resolve("userland/libmini"))
        inputs.dir(bootstrapRoot)
        outputs.dir(output)
        doFirst {
            output.mkdirs()
        }
        commandLine("python3", packer, "-o", output.resolve("hello.bin"),
            "kernel=$kernel", "ramdisk=$hello", "--cmdline",
            "debug=0x8 serial=3 cpus=1")
        doLast {
            val llvm = androidComponents.sdkComponents.sdkDirectory.get().asFile
                .resolve("ndk/${android.ndkVersion}/toolchains/llvm/prebuilt")
                .listFiles()
                .orEmpty()
                .single { it.resolve("bin/clang").isFile }
                .resolve("bin")
            val intermediates = layout.buildDirectory.dir("intermediates/qemuLoader").get().asFile
            intermediates.mkdirs()
            project.exec {
                environment("HAKIOS_LOADER_CC", llvm.resolve("clang"))
                environment("HAKIOS_LOADER_LD", llvm.resolve("lld-link"))
                environment("HAKIOS_LOADER_OUT", output.resolve("loader.efi"))
                environment("HAKIOS_LOADER_OBJ", intermediates.resolve("loader.obj"))
                environment("HAKIOS_APK_RAMFB", "1")
                commandLine("bash", loader.resolve("build.sh"))
            }
            project.exec {
                environment("HAKIOS_APK_LATENCY", if (apkLatency.get()) "1" else "0")
                commandLine("bash", diskBoot, output.resolve("ios.bin"), bootstrapRoot, iosKernel,
                    graphicsRegistry?.absolutePath.orEmpty(), if (guestTiming.get()) "trace" else "",
                    guestCpuCap.get().toString())
            }
        }
    }
}

val stageQemuLibraries = qemuRuntime.orNull?.let { runtime ->
    tasks.register<Exec>("stageQemuLibraries") {
        val packer = rootProject.file("prepare-qemu-runtime.py")
        val source = runtime.resolve("jniLibs/arm64-v8a")
        val output = qemuRuntimeLibraries.map { it.dir("arm64-v8a") }
        inputs.file(packer)
        inputs.dir(source)
        outputs.dir(output)
        commandLine("python3", packer, "--stage-libraries", source, output.get().asFile)
    }
}

val buildScanout = qemuRuntime.orElse(metalRuntime).orNull?.let {
    tasks.register<Exec>("buildScanout") {
        val source = file("src/main/cpp/scanout.c")
        val guestGpu = file("src/main/cpp/guest_gpu.c")
        val gpuProtocol = rootProject.file("../../xnuloader/bootstub/hkgpu.h")
        val touchProtocol = rootProject.file("../../xnu/files/bsd/sys/hakios.apktouch.h")
        val notifyProtocol = rootProject.file("../../xnu/files/bsd/sys/hakios.apkgpu.h")
        val output = scanoutLibraries.map { it.file("arm64-v8a/libhakios_scanout.so") }
        inputs.files(source, guestGpu, gpuProtocol, touchProtocol, notifyProtocol)
        inputs.property("ndkVersion", android.ndkVersion)
        outputs.file(output)
        doFirst {
            val clang = androidComponents.sdkComponents.sdkDirectory.get().asFile
                .resolve("ndk/${android.ndkVersion}/toolchains/llvm/prebuilt")
                .listFiles().orEmpty().single { it.resolve("bin/clang").isFile }
                .resolve("bin/aarch64-linux-android31-clang")
            val destination = output.get().asFile
            destination.parentFile.mkdirs()
            commandLine(clang, "-O2", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC",
                "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
                "-I${gpuProtocol.parent}", "-I${touchProtocol.parent}", source, guestGpu, "-landroid", "-ljnigraphics", "-lGLESv3", "-lEGL", "-llog", "-o", destination)
        }
    }
}

val buildWifiBinding = qemuRuntime.orNull?.let {
    tasks.register<Exec>("buildWifiBinding") {
        val source = file("src/main/cpp/wifi_binding.c")
        val output = qemuLibraries.map { it.file("arm64-v8a/libhakios_wifi.so") }
        inputs.file(source)
        inputs.property("ndkVersion", android.ndkVersion)
        outputs.file(output)
        doFirst {
            val clang = androidComponents.sdkComponents.sdkDirectory.get().asFile
                .resolve("ndk/${android.ndkVersion}/toolchains/llvm/prebuilt")
                .listFiles().orEmpty().single { it.resolve("bin/clang").isFile }
                .resolve("bin/aarch64-linux-android31-clang")
            val destination = output.get().asFile
            destination.parentFile.mkdirs()
            commandLine(clang, "-O2", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC",
                "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
                source, "-landroid", "-ldl", "-o", destination)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(buildAvfBootstub)
    prepareQemuAssets?.let { dependsOn(it) }
    stageQemuLibraries?.let { dependsOn(it) }
    buildScanout?.let { dependsOn(it) }
    buildWifiBinding?.let { dependsOn(it) }
}

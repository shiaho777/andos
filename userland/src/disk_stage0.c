#include "mini.h"

int
main(int argc, char **argv, char **envp)
{
	char root_switch[] = "/system private/preboot";
	char *init_argv[] = { "/redwood/sbin/init", NULL };
	int console = open("/dev/console", O_RDWR, 0);

	(void)argc;
	(void)argv;
	if (console >= 0) {
		dup2(console, 0);
		dup2(console, 1);
		dup2(console, 2);
		if (console > 2) {
			close(console);
		}
	}

	if (mount("apfs", "/system", MNT_RDONLY, (void *)"/dev/rvblk0") != 0) {
		printf("disk-stage0: mounting iOS system disk failed: %s\n", strerror(errno));
		return 1;
	}
	if (sysctlbyname("kern.hakios_switch_root", NULL, NULL, root_switch, sizeof(root_switch) - 1) != 0) {
		printf("disk-stage0: switching to iOS system disk failed: %s\n", strerror(errno));
		return 1;
	}
	if (chdir("/") != 0 ||
	    mount("bindfs", "/redwood", MNT_RDONLY, (void *)"/private/preboot/redwood") != 0) {
		printf("disk-stage0: mounting HakiOS bootstrap failed: %s\n", strerror(errno));
		return 1;
	}
	struct stat st;
#ifdef HAKIOS_METAL_BOARD
	if (stat("/System/Library/Frameworks/QuartzCore.framework/default.metallib", &st) != 0 ||
	    st.st_size != 1014208) {
		printf("disk-stage0: missing or invalid QuartzCore default.metallib, rebuild the iOS 16.5 system disk\n");
		return 1;
	}
	if (stat("/System/Library/Frameworks/MetalPerformanceShaders.framework/Frameworks/MPSImage.framework/default.metallib", &st) != 0 ||
	    st.st_size != 16514532) {
		printf("disk-stage0: missing or invalid MPSImage default.metallib, rebuild the iOS 16.5 system disk\n");
		return 1;
	}
	if (stat("/System/Library/PrivateFrameworks/RenderBox.framework/default.metallib", &st) != 0 ||
	    st.st_size != 655304) {
		printf("disk-stage0: missing or invalid RenderBox default.metallib, rebuild the iOS 16.5 system disk\n");
		return 1;
	}
#endif
	if (stat("/redwood/lib/Extensions/reims-graphics.bundle", &st) == 0 &&
	    mount("bindfs", "/System/Library/Extensions", MNT_RDONLY | MNT_UNION,
	    (void *)"/private/preboot/redwood/lib/Extensions") != 0) {
		printf("disk-stage0: mounting Metal driver failed: %s\n", strerror(errno));
		return 1;
	}
	printf("disk-stage0: mounted the iOS system disk\n");
	execve(init_argv[0], init_argv, envp);
	printf("disk-stage0: starting init failed: %s\n", strerror(errno));
	return 1;
}

/*
 * MiniIOMobileFramebuffer: a stand-in for Apple's display driver family, as seen by
 * IOMobileFramebuffer.framework (and through it by CoreAnimation's window server).
 *
 * The display is the framebuffer the boot loader left us (the one the kernel's text console
 * draws on). There is no hardware behind it that we drive: a "swap" copies the pixels of the
 * surfaces of its layers into that memory, and "vsync" is a timer.
 *
 * The protocol (selectors and the layout of the swap request) was worked out from the
 * user-space side of iOS 16.5. Everything not implemented is logged once.
 */

#include <IOKit/IOLib.h>
#include <IOKit/IOLocks.h>
#include <IOKit/IOKitKeys.h>
#include <IOKit/IOMessage.h>
#include <IOKit/IOService.h>
#include <IOKit/IOUserClient.h>
#include <IOKit/IODeviceTreeSupport.h>
#include <libkern/c++/OSData.h>
#include <libkern/c++/OSNumber.h>
#include <libkern/c++/OSDictionary.h>
#include <libkern/c++/OSArray.h>
#include <libkern/c++/OSBoolean.h>
#include <kern/thread_call.h>
#include <kern/thread.h>
#include <kern/clock.h>
#include <pexpert/pexpert.h>
#include <sys/systm.h>
#include <sys/proc.h>
#include <vm/memory_types.h>
#include "../../bsd/sys/hakios.apkgpu.h"
extern "C" int hakios_apkgpu_wait(uint64_t ticket, uint32_t generation);

extern "C" {
#include <console/video_console.h>
extern struct vc_info vinfo;            /* the boot framebuffer, as the text console knows it */
}

#include <IOKit/IOBufferMemoryDescriptor.h>

#include "MiniIOSurface.h"
#include "MiniVideo.h"
#include "../../bsd/sys/hakios.panel.h"

extern "C" void hakios_tl(const char * format, ...) __printflike(1, 2);

/* IOConnectCallMethod selectors of the framebuffer user client (iOS 16.5) */
enum {
	kFBMethodGetLayerDefaultSurface = 3,
	kFBMethodGetID                  = 7,
	kFBMethodRequestPowerChange     = 12,
	kFBMethodSwapSignal             = 20,
	kFBMethodGetDigitalOutState     = 25,
	kFBMethodGetDotPitch            = 28,
	kFBMethodGetDisplayArea         = 29,
	kFBMethodSwapCancel             = 52,
	kFBMethodGetColorRemapMode      = 57,
	kFBMethodNotifications          = 72,
	kFBMethodChangeFrameInfo        = 73,
	kFBMethodSupportedFrameInfo     = 74,
	kFBMethodGetCurrentAbsoluteTime = 77,
	kFBMethodGetBlock               = 79,
	kFBMethodSwapCancelAll          = 81,
	kFBMethodGetProtectionOptions   = 82,
};

/* The swap request (IOMobileFramebufferSwapEnd): 0x46c bytes, of which we read these. */
#define SWAP_SIZE               (unsigned)sizeof(HkPanelSwap)
#define SWAP_ID                 offsetof(HkPanelSwap, id)
#define SWAP_SURFACE(layer)     (offsetof(HkPanelSwap, surface) + sizeof(uint32_t) * (layer))
#define SWAP_SOURCE(layer)      (offsetof(HkPanelSwap, source) + sizeof(HkPanelRect) * (layer))
#define SWAP_DEST(layer)        (offsetof(HkPanelSwap, destination) + sizeof(HkPanelRect) * (layer))
#define SWAP_LAYERS_SET         offsetof(HkPanelSwap, set)
#define SWAP_LAYERS_CLEARED     offsetof(HkPanelSwap, cleared)
#define SWAP_LAYERS             4

static_assert(SWAP_SIZE == 0x46c && SWAP_ID == 0x50 && SWAP_SURFACE(0) == 0x54 &&
    SWAP_SOURCE(0) == 0x64 && SWAP_DEST(0) == 0xc4 && SWAP_LAYERS_SET == 0x104 && SWAP_LAYERS_CLEARED == 0x108, "swap layout");

#define kFBNotifyVSync          5
#define kFBNotifyTypes          8
#define kFBRefreshHz            60                      /* unless boot-arg fb_hz says otherwise */

#define FRAME_TIMES             64                      /* milliseconds told apart between two frames */
#define FRAME_PAUSE             90                      /* from so many on, nothing was moving: not a slow frame */
#define SWAP_GPU_MS             500                     /* a frame the GPU has not drawn by then is shown as it is */
#define SWAP_HELD_MS            700                     /* a swap that cannot be taken by then is not shown at all */

#define FOURCC(a, b, c, d) ((uint32_t)(a) << 24 | (uint32_t)(b) << 16 | (uint32_t)(c) << 8 | (uint32_t)(d))

static uint64_t gFBLogged[2];           /* selectors already reported */
static uint8_t  gFBCalls[128];          /* how many calls of each selector were traced */

/*
 * The display user space is told about. The system carries the identity of the iPhone X
 * (see the loader), and iOS knows what screen that phone has: with any other size
 * MobileGestalt reports an unknown screen class and the user interface has no layout for it.
 * So the display is always the iPhone's, and a swap scales the picture to the panel that is
 * really there (in QEMU the loader makes the panel exactly this size and nothing is scaled).
 * Boot-args fbwidth= and fbheight= change the size reported.
 */
#define kFBDefaultWidth         1125
#define kFBDefaultHeight        2436
#define kFBDotsPerInch          458

static TUNABLE(uint32_t, gFBWidth, "fbwidth", kFBDefaultWidth);
static TUNABLE(uint32_t, gFBHeight, "fbheight", kFBDefaultHeight);
/*
 * Boot-arg fbscale=2: the same 375 x 812 points drawn at two pixels a point instead of three.
 * Everything that is drawn is drawn by the processor, and this is 2.25 times fewer pixels to
 * draw; the picture is then enlarged to the panel and is that much less sharp.
 */
#define kFBPointsWide           375
#define kFBPointsHigh           812
#define kFBDefaultScale         3
static TUNABLE(uint32_t, gFBScale, "fbscale", 0);
/* Boot-arg fbtrace=N: log the first N calls of every selector (default 3). */
static TUNABLE(uint32_t, gFBTrace, "fbtrace", 3);

/*
 * A recording of the screen, for a machine one cannot look at while it runs (the phone is
 * reached only through the boot loader, before and after the kernel).
 * Boot-args rec_secs=N [rec_start=S] [rec_mb=M]: from S seconds after the first frame, for N
 * seconds, every frame that is shown is also kept -- one pixel of every REC_STEP in each
 * direction, three bytes a pixel -- in a piece of memory of M megabytes (default 480, which
 * is 520 frames) that is left in place when the kernel returns to the loader. The loader
 * hands it to the host ("xl recording"), where tools/recording.py makes a video of it.
 *
 *   struct rec_header, then per frame: struct rec_frame, width * height pixels (R, G, B)
 *
 * Boot-arg rec_ring=1: when the memory is full the recording does not stop but goes on over its
 * oldest frames, so that what it holds at the end is the last of the run: for something that
 * happens once in a long session, the run is ended right after it (five fingers) and the frames
 * before it are there. The header ("RWREC003") says where the oldest frame is (frames are all
 * the same size, one after the other) and when the recording began, in the kernel's time, for the
 * frames to be matched with what the window server's per-frame lines (glframes=1,
 * userland/src/eagl.c) say. rec_step=N (2 to 8, default 3) keeps one pixel of every N instead of 3:
 * N = 4 holds 1.8 times as many frames, 6 four times. The memory is taken from the system's for the
 * whole run: 640 MB of it under a long session of applications had iOS killing processes for
 * memory, SpringBoard and the window server among them (two respring in one run); 256 did not.
 */
static TUNABLE(uint32_t, gRecSeconds, "rec_secs", 0);
static TUNABLE(uint32_t, gRecStart, "rec_start", 0);
static TUNABLE(uint32_t, gRecMegabytes, "rec_mb", 480);
static TUNABLE(uint32_t, gRecRing, "rec_ring", 0);
static TUNABLE(uint32_t, gRecStep, "rec_step", 3);
static TUNABLE(uint32_t, gDiff, "fb_diff", 0);
/*
 * Boot-arg fb_filter=0: the picture is scaled to the panel nearest neighbour, as it once was. The
 * iPhone's 1125 x 2436 on this panel's 1080 x 2400 is 45 columns and 36 rows fewer: nearest
 * neighbour leaves out every 25th column and every 67th row, and where one of them goes through a
 * letter or a slanting line, that is a step in it or a stroke a pixel thinner -- text and lines a
 * little crooked, here and there and never in the same places twice. By default every pixel of the
 * panel is worked out from the four of the picture around where it falls (bilinear).
 */
static TUNABLE(uint32_t, gFilter, "fb_filter", 1);
static TUNABLE(uint32_t, gRefreshHz, "fb_hz", kFBRefreshHz);
static TUNABLE(uint32_t, gOnTheBeat, "fb_beat", 1);
static TUNABLE(uint32_t, gApkScanout, "apk_scanout", 0);
static TUNABLE(uint32_t, gMetalScanout, "hk_reims", 0);
static TUNABLE(uint32_t, gApkLatency, "apk_latency", 0);
static TUNABLE(uint32_t, gApkGpuEvents, "apk_gpu_events", 0);
/*
 * Boot-arg fb_threads=N (1 to 8): so many processors scale a frame onto the panel together (see
 * drawRows()). Three by default: a frame is in the panel's memory 3 ms after its turn instead of 9
 * to 10 (the phone, 15 October; fb_threads=1 is how it was).
 */
static TUNABLE(uint32_t, gThreads, "fb_threads", 3);
#define SWAP_QUEUE              2                       /* frames that may wait for the panel at most (fb_queue) */
static TUNABLE(uint32_t, gQueue, "fb_queue", 2);
static inline unsigned
swapQueue(void)
{
	return gQueue >= 1 && gQueue <= SWAP_QUEUE ? gQueue : 1;
}
/*
 * Boot-arg touch_lat=1: a line for every swap handed over ("tl: s ID at US") and for every frame
 * put on the panel ("tl: v ID ready US shown US done US": the GPU done with it, its beat come, the
 * pixels in the panel's memory), in microseconds of mach_absolute_time, for measuring how long a
 * touch takes to show (tools/latency.py; the touch's own lines: bsd/dev/hakios.input.c).
 */
static TUNABLE(uint32_t, gTouchLat, "touch_lat", 0);
/* Boot-arg virtio_hakios=1: after each frame is in the panel, one CREATE_IMAGE
 * (the first time) and one FRAME_END, then a single store to the doorbell page.
 * The pixel copy into the boot framebuffer stays; this is the exit, not a new renderer. */
static TUNABLE(uint32_t, gHakiosGpu, "virtio_hakios", 0);

static inline uint64_t
micros(uint64_t absolute)
{
	uint64_t ns;

	absolutetime_to_nanoseconds(absolute, &ns);
	return ns / 1000;
}

static inline uint32_t
refreshHz(void)
{
	return gRefreshHz >= 1 && gRefreshHz <= 240 ? gRefreshHz : kFBRefreshHz;
}
static inline uint32_t
recStep(void)
{
	return gRecStep >= 2 && gRecStep <= 8 ? gRecStep : 3;
}
#define REC_STEP        recStep()

struct rec_header {
	char     magic[8];              /* "RWREC003" */
	uint32_t width, height;
	uint32_t frames;
	uint32_t oldest;                /* the place of the oldest frame (rec_ring; 0 until the memory has once been full) */
	uint64_t began;                 /* when the first frame was recorded, in nanoseconds of the kernel's time */
};
struct rec_frame {
	uint64_t nanoseconds;           /* since the first frame of the recording */
};

extern "C" uint64_t loader_recording[3];        /* { physical address, bytes, kernel address }: osfmk/arm64/loader_return.c */

static uint32_t
swapWord(const uint8_t * swap, unsigned offset)
{
	uint32_t value;

	memcpy(&value, swap + offset, sizeof(value));
	return value;
}

static bool
fullSwapRect(const uint8_t *swap, unsigned offset, uint32_t width, uint32_t height)
{
	int32_t rect[4];
	memcpy(rect, swap + offset, sizeof(rect));
	return rect[2] <= 0 || rect[3] <= 0 ||
	    (rect[0] == 0 && rect[1] == 0 && (uint32_t)rect[2] == width && (uint32_t)rect[3] == height);
}

/* * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * */

struct RowJob;

extern "C" vm_offset_t ml_io_map(vm_offset_t phys_addr, vm_size_t size);
extern "C" vm_offset_t ml_io_map_unmappable(vm_offset_t phys_addr, vm_size_t size, unsigned int flags);

#define HKGPU_GL_SPAN 0x110000u
#define APK_GPU_UART_PA 0x09040000u
#define APK_GPU_UART_CONTROL 0x30u

static uint64_t
apk_draw_address(uint64_t span)
{
	uint64_t address = 0;
	if (!gApkScanout || !PE_parse_boot_argn("apk_draw_pa", &address, sizeof(address)) ||
	    address < 0x40000000 || address > 0x48000000 - span || (address & 0x3fff) != 0) {
		return 0;
	}
	return address;
}

struct SwapReceipt {
	uint64_t ticket;
	uint32_t id;
};

class IOMobileFramebuffer : public IOService
{
	OSDeclareDefaultStructors(IOMobileFramebuffer);

public:
	IOLock *        fLock;
	uint8_t *       fBase;                  /* the boot framebuffer: the panel */
	uint32_t *      fScanout;
	uint32_t *      fDrawCtrl;
	uint64_t        fRefreshPeriod;
	bool            fHostRefresh;
	volatile uint32_t *fGpuNotify;
	uint32_t        fDrawSequence, fPanelSequence;
	uint32_t        fApkExtraLayers;
	uint32_t *      fApkPanelCache;
	uint32_t **     fApkRows;
	bool            fApkBandsValid;
	uint64_t        fApkBandSerial;
	unsigned long long fApkBands[HAKIOS_APKGPU_BANDS];
	MiniIOSurface * fApkSurface[SWAP_LAYERS];
	int32_t         fApkSource[SWAP_LAYERS][4], fApkDest[SWAP_LAYERS][4];
	uint32_t        fApkVersion[SWAP_LAYERS];
	MiniApkSurfaceContent fApkContent[SWAP_LAYERS], fSwapContent[SWAP_QUEUE][SWAP_LAYERS];
	uint32_t        fPanelWidth, fPanelHeight, fRowBytes;
	uint32_t        fWidth, fHeight;        /* the display as user space sees it */
	MiniIOSurface * fDefaultSurface;
	uint32_t        fSwapID;
	uint32_t        fSwapsShown;
	uint32_t        fLayersShown;           /* which layers the last swap had a surface in */
	bool            fGraphics;              /* the text console has been told to stop */
	/*
	 * A frame goes to the panel when the GPU is done with it: a thread of ours waits for that
	 * and copies it there, and whoever made the frame is back at the next one meanwhile. One
	 * frame waits at a time: the swap after it is held, in SwapEnd, until this one is being
	 * copied to the panel. Whoever draws is so at most two frames ahead of the panel, and
	 * needs a third surface to be that: CoreAnimation makes itself a new one for every frame.
	 * By default two frames may wait (boot-arg fb_queue=1: one, as before): CoreAnimation draws on a
	 * clock of its own, and a SwapEnd held past its next tick makes that tick late, the clock going
	 * on from there (rc.jobs.fps: 28% of the frames over 16.7 ms with two, 33% with one).
	 */
	IOLock *        fSwapLock;              /* around the next five */
	uint8_t         fSwap[SWAP_QUEUE][SWAP_SIZE];   /* the swaps on their way to the panel (fb_queue), from fSwapFirst on */
	MiniIOSurface * fSwapSurfaces[SWAP_QUEUE][SWAP_LAYERS]; /* ... their surfaces, held from SwapEnd on: their maker may let go of them */
	unsigned        fSwapFirst, fSwapsWaiting;
	uint64_t        fSubmitted, fCompleted;
	/*
	 * ... and not whenever the GPU happens to be done, but on a beat of the refresh rate
	 * (boot-arg fb_beat=0: at once): frames then follow each other at an even pace whatever
	 * each took to draw, as long as there is one for every beat. The beat is this driver's own.
	 * (CoreAnimation does not go by the refresh notifications of this driver -- it never asks
	 * for them -- but by a clock of its own at the rate it reads here; and where the panel's
	 * scan is nobody can read: the display block's register clock is off.) It starts with a
	 * frame that comes later than a beat and a half after the one before -- the first after a
	 * pause, or every one of a renderer that does not keep up, the software one: such a frame
	 * is shown at once, a beat would only make it later still -- and gives way by an eighth of
	 * what a frame is early or late, so that frames are ready some six milliseconds before
	 * their beat: neither a slow one nor a quick one then lands on the wrong side of it.
	 */
	uint64_t        fBeat;                  /* the beat the last frame was shown on */
	uint64_t        fReady;                 /* when the last frame was ready to be shown */
	uint32_t        fStatOnBeat;            /* frames that waited for a refresh, and for how long together */
	uint64_t        fStatBeatWait;
	uint32_t        fStatSurfaces[8];       /* the first different surfaces the bottom layer was given */
	uint32_t        fStatHeld, fStatLost;   /* swaps that waited for the one before; that gave up waiting */
	uint64_t        fSwapTime;              /* when the last swap was handed over */
	uint32_t        fStatSwapsLate;         /* swaps that came more than a refresh and a quarter after the one before (and no pause) */
	uint64_t        fStatWaiting;           /* how long frames waited for the GPU here */
	/* how the display is doing: frames and time spent drawing them here since fStatSince */
	uint32_t        fStatFrames;
	uint64_t        fStatSince, fStatDrawing;
	/* ... and how evenly: the time from each frame to the next, counted by the millisecond (the last count: longer) */
	uint64_t        fLastFrame;
	uint32_t        fFrameTimes[FRAME_TIMES + 1], fFramePauses, fFrameLongest;
	/* boot-arg fb_diff=1: which pixels of the panel each frame changed (it costs: the panel's memory is slow to read) */
	bool            fDiff;
	uint64_t        fDiffPixels;
	uint32_t        fDiffLeft, fDiffTop, fDiffRight, fDiffBottom;
	/* the screen recording, if one was asked for */
	uint32_t *      fColumn;                /* drawLayer(): source column for every panel column */
	uint16_t *      fColumnWeight;          /* ... with fb_filter: how much of the column after it, of 256 */
	uint32_t *      fBlendRow;              /* ... and a row of the picture blended from two (fBlendRowSize pixels) */
	uint32_t        fBlendRowSize;
	uint8_t *       fRecBase;
	uint64_t        fRecSize, fRecUsed;
	uint64_t        fFirstFrame, fRecFirst; /* when the first frame was shown, and the first recorded */
	bool            fRecDone;
	bool            fRecWrapped;            /* (rec_ring) the memory has been full once: frames go over the oldest */

	virtual bool start(IOService * provider) APPLE_KEXT_OVERRIDE;
	bool publishModes(uint32_t hz);
	uint64_t refreshPeriod() const { return __atomic_load_n(&fRefreshPeriod, __ATOMIC_ACQUIRE); }
	MiniIOSurface * defaultSurface(void);
	IOReturn present(const uint8_t *swap, SwapReceipt *receipts);
	IOReturn waitForSwap(uint32_t id, const SwapReceipt *receipts);
	void show(const uint8_t * swap, MiniIOSurface ** surfaces, const MiniApkSurfaceContent *content);
	void kickGpu(void);
	void updateApkLayers(const uint8_t *swap, MiniIOSurface **surfaces, const MiniApkSurfaceContent *content);
	void prepareApkScene(struct hakios_apk_scene *scene, bool video = false);
	unsigned selectApkBandPlane(const struct hakios_apk_scene &scene);
	void publishApkScene(struct hakios_apk_layer_channel *channel, const struct hakios_apk_scene *scene, bool direct);
	void presenter(void);
	static void presenterMain(void * self, wait_result_t result);
	void reportFrameTimes(void);
	void drawLayer(MiniIOSurface * s, const int32_t * src, const int32_t * dst, bool trackBands = false, bool over = false,
	    const int32_t *cover = nullptr);
	void drawRow(const struct RowJob *job, int32_t y, uint32_t *to, uint32_t *blendRow);
	void drawRows(const struct RowJob * job, int32_t y0, int32_t y1, uint32_t * blendRow, unsigned worker);
	static void helperMain(void * self, wait_result_t result);
	/* the scaling shared out (fb_threads): fThreads drawers, the presenter and fThreads - 1 helpers */
	unsigned        fThreads;
	IOLock *        fHelperLock;
	const struct RowJob * fHelperJob;
	uint64_t        fHelperGeneration;
	unsigned        fHelpersBusy, fHelpersStarted;
	uint32_t *      fHelperBlend[7];
	void record(MiniIOSurface * s);
};

OSDefineMetaClassAndStructors(IOMobileFramebuffer, IOService);

static bool
setNumber(OSDictionary * dict, const char * key, uint64_t value)
{
	OSNumber * n = OSNumber::withNumber(value, 32);

	if (n == NULL) return false;
	bool stored = dict->setObject(key, n);
	n->release();
	return stored;
}

/*
 * The modes of the display, the way CoreAnimation reads them (the properties TimingElements
 * and ColorElements; without a mode it draws nothing). One timing, the panel's size at
 * 60 Hz (boot-arg fb_hz=N: at N), with one colour mode, 8-bit RGB. The identifiers are what "the current mode"
 * (block 0x40) answers with.
 */
#define kFBTimingID     1
#define kFBColorID      1

static OSDictionary *
timingAxis(uint32_t size, uint32_t rate)
{
	OSDictionary *axis = OSDictionary::withCapacity(4);
	if (axis && (!setNumber(axis, "Active", size) || !setNumber(axis, "Total", size) ||
	    !setNumber(axis, "SyncRate", rate) || !setNumber(axis, "PreciseSyncRate", rate))) {
		OSSafeReleaseNULL(axis);
	}
	return axis;
}

static OSArray *
displayColors()
{
	OSDictionary * color = OSDictionary::withCapacity(8);
	OSArray * colors = OSArray::withCapacity(1);
	if (!color || !colors || !setNumber(color, "ID", kFBColorID) || !setNumber(color, "PixelEncoding", 0) ||
	    !setNumber(color, "Depth", 8) || !setNumber(color, "Colorimetry", 1) || !setNumber(color, "EOTF", 1) ||
	    !setNumber(color, "DynamicRange", 0) || !setNumber(color, "Score", 1) ||
	    !color->setObject("IsVirtual", kOSBooleanFalse) || !colors->setObject(color)) {
		OSSafeReleaseNULL(colors);
	}
	OSSafeReleaseNULL(color);
	return colors;
}

bool
IOMobileFramebuffer::publishModes(uint32_t hz)
{
	OSObject *colors = copyProperty("ColorElements");
	if (!colors) {
		colors = displayColors();
		if (!colors || !setProperty("ColorElements", colors)) {
			OSSafeReleaseNULL(colors);
			return false;
		}
	}
	OSDictionary *horizontal = timingAxis(fWidth, hz << 16);
	OSDictionary *vertical = timingAxis(fHeight, hz << 16);
	OSDictionary *timing = OSDictionary::withCapacity(8);
	OSArray *timings = OSArray::withCapacity(1);
	bool published = horizontal && vertical && timing && timings && setNumber(timing, "ID", kFBTimingID) &&
	    setNumber(timing, "Score", 1) && timing->setObject("IsVirtual", kOSBooleanFalse) &&
	    timing->setObject("IsOverscanned", kOSBooleanFalse) && timing->setObject("HorizontalAttributes", horizontal) &&
	    timing->setObject("VerticalAttributes", vertical) && timing->setObject("ColorModes", colors) &&
	    timings->setObject(timing) && setProperty("TimingElements", timings);
	OSSafeReleaseNULL(timings);
	OSSafeReleaseNULL(colors);
	OSSafeReleaseNULL(timing);
	OSSafeReleaseNULL(horizontal);
	OSSafeReleaseNULL(vertical);
	return published;
}

extern "C" void
hakios_apk_apply_refresh(uint32_t hz)
{
	OSDictionary *matching = IOService::serviceMatching("IOMobileFramebuffer");
	if (!matching) return;
	IOService *service = IOService::copyMatchingService(matching);
	matching->release();
	IOMobileFramebuffer *fb = OSDynamicCast(IOMobileFramebuffer, service);
	if (fb && fb->fHostRefresh && hz >= 1 && hz <= 240 && fb->publishModes(hz)) {
		uint64_t period;
		nanoseconds_to_absolutetime(NSEC_PER_SEC / hz, &period);
		__atomic_store_n(&fb->fRefreshPeriod, period, __ATOMIC_RELEASE);
		fb->messageClients(kIOMessageServicePropertyChange);
		__atomic_store_n(fb->fDrawCtrl + HAKIOS_APKGPU_APPLIED_HZ_OFFSET / 4, hz, __ATOMIC_RELEASE);
	}
	OSSafeReleaseNULL(service);
}

bool
IOMobileFramebuffer::start(IOService * provider)
{
	thread_t thread;

	if (!IOService::start(provider)) {
		return false;
	}
	if (vinfo.v_baseaddr == 0 || vinfo.v_width == 0 || vinfo.v_height == 0 || vinfo.v_depth != 32) {
		IOLog("MiniIOMobileFramebuffer: no usable boot framebuffer (%ux%u, depth %u)\n", vinfo.v_width, vinfo.v_height,
		    vinfo.v_depth);
		return false;
	}
	const uint32_t hz = refreshHz();
	nanoseconds_to_absolutetime(NSEC_PER_SEC / hz, &fRefreshPeriod);
	fLock = IOLockAlloc();
	fSwapLock = IOLockAlloc();
	if (kernel_thread_start(&IOMobileFramebuffer::presenterMain, this, &thread) != KERN_SUCCESS) {
		IOLog("MiniIOMobileFramebuffer: no thread to put frames on the panel with\n");
		return false;
	}
	thread_set_thread_name(thread, "frames to the panel");
	thread_deallocate(thread);
	fThreads = gThreads >= 1 && gThreads <= 8 ? gThreads : 1;
	fHelperLock = IOLockAlloc();
	for (unsigned i = 0; i + 1 < fThreads; i++) {
		if (kernel_thread_start(&IOMobileFramebuffer::helperMain, this, &thread) != KERN_SUCCESS) {
			fThreads = i + 1;
			break;
		}
		thread_set_thread_name(thread, "frames to the panel: a helper");
		thread_deallocate(thread);
	}
	fBase = (uint8_t *) vinfo.v_baseaddr;
	fPanelWidth = vinfo.v_width;
	fPanelHeight = vinfo.v_height;
	fRowBytes = vinfo.v_rowbytes;
	if (gApkScanout && fRowBytes >= fPanelWidth * 4 + 8) {
		fScanout = (uint32_t *)(fBase + fPanelWidth * 4);
		__atomic_store_n(fScanout, 0x484b5343, __ATOMIC_RELAXED);
		__atomic_store_n(fScanout + 1, 0, __ATOMIC_RELEASE);
		uint64_t address = apk_draw_address(HKGPU_GL_SPAN);
		if (address) fDrawCtrl = (uint32_t *)ml_io_map_unmappable(address, PAGE_SIZE, VM_WIMG_COPYBACK);
		if (fDrawCtrl) {
			auto *channel = (struct hakios_apk_layer_channel *)((uint8_t *)fDrawCtrl + HAKIOS_APKGPU_LAYER_OFFSET);
			__atomic_store_n(&channel->kernel, HAKIOS_APKGPU_LAYER_MAGIC, __ATOMIC_RELEASE);
		}
		if (fDrawCtrl && gApkGpuEvents) {
			fGpuNotify = (volatile uint32_t *)ml_io_map(APK_GPU_UART_PA, PAGE_SIZE);
			if (fGpuNotify) fGpuNotify[APK_GPU_UART_CONTROL / sizeof(uint32_t)] = 0x301;
		}
	}
	fWidth = gFBWidth ? gFBWidth : fPanelWidth;
	fHeight = gFBHeight ? gFBHeight : fPanelHeight;
	if (gFBScale != 0 && gFBScale != kFBDefaultScale) {
		static const char * const places[][2] = { { "/chosen", "display-scale" }, { "/product", "artwork-scale-factor" } };
		uint32_t scale = gFBScale;

		fWidth = kFBPointsWide * scale;
		fHeight = kFBPointsHigh * scale;
		/* what the loader's device tree says about the scale is where MobileGestalt has it from */
		for (unsigned i = 0; i < sizeof(places) / sizeof(places[0]); i++) {
			IORegistryEntry * node = IORegistryEntry::fromPath(places[i][0], gIODTPlane);

			if (node != NULL) {
				node->setProperty(places[i][1], &scale, sizeof(scale));
				node->release();
			}
		}
	}
	fColumn = IONewZero(uint32_t, fPanelWidth);
	fColumnWeight = IONewZero(uint16_t, fPanelWidth);
	fDiff = gDiff != 0;
	fDiffLeft = fDiffTop = ~0u;
	IOLog("MiniIOMobileFramebuffer: display %ux%u on a panel of %ux%u (%u bytes per row)\n", fWidth, fHeight,
	    fPanelWidth, fPanelHeight, fRowBytes);

	if (gRecSeconds != 0) {
		/* one piece of physical memory: the loader will send it over USB as it lies */
		IOBufferMemoryDescriptor * memory = IOBufferMemoryDescriptor::inTaskWithPhysicalMask(kernel_task,
		    kIODirectionInOut | kIOMemoryPhysicallyContiguous, (mach_vm_size_t) gRecMegabytes << 20, ~0ULL);

		if (memory != NULL) {
			struct rec_header * header = (struct rec_header *) memory->getBytesNoCopy();

			fRecBase = (uint8_t *) header;
			fRecSize = (uint64_t) gRecMegabytes << 20;
			fRecUsed = sizeof(*header);
			bzero(header, sizeof(*header));
			memcpy(header->magic, "RWREC003", 8);
			header->width = fWidth / REC_STEP;
			header->height = fHeight / REC_STEP;
			loader_recording[0] = memory->getPhysicalSegment(0, NULL);
			loader_recording[1] = fRecUsed;
			loader_recording[2] = (uint64_t) (uintptr_t) fRecBase;
			IOLog("MiniIOMobileFramebuffer: recording %u s of the screen at %ux%u from second %u, into %u MB at %#llx%s\n",
			    gRecSeconds, header->width, header->height, gRecStart, gRecMegabytes, loader_recording[0],
			    gRecRing ? ", the last of it kept (rec_ring)" : "");
		} else {
			IOLog("MiniIOMobileFramebuffer: no memory for a recording of %u MB\n", gRecMegabytes);
		}
	}

	setProperty(kIOUserClientClassKey, "IOMobileFramebufferUserClient");
	/* for who draws with the GPU (userland/src/eagl.c): a frame need not be waited for before it is handed over */
	setProperty("HakiosWaitsForGPU", kOSBooleanTrue);
	if (publishModes(hz) && fDrawCtrl) {
		IORegistryEntry *chosen = IORegistryEntry::fromPath("/chosen", gIODTPlane);
		fHostRefresh = chosen && chosen->getProperty("hakios,host-refresh");
		OSSafeReleaseNULL(chosen);
		if (fHostRefresh) __atomic_store_n(fDrawCtrl + HAKIOS_APKGPU_APPLIED_HZ_OFFSET / 4, hz, __ATOMIC_RELEASE);
	}
	setName("disp0");
	registerService();
	return true;
}

/* Keep a small copy of the frame that is about to be shown (the surface is the whole screen). */
void
IOMobileFramebuffer::record(MiniIOSurface * s)
{
	struct rec_header * header = (struct rec_header *) fRecBase;
	uint64_t now = mach_absolute_time(), since_first, since_start = 0, frame_size;
	struct rec_frame * frame;
	uint8_t * to;

	if (fFirstFrame == 0) {
		fFirstFrame = now;
	}
	if (fRecBase == NULL || fRecDone || s->info.width < fWidth || s->info.height < fHeight) {
		return;
	}
	absolutetime_to_nanoseconds(now - fFirstFrame, &since_first);
	if (since_first < (uint64_t) gRecStart * NSEC_PER_SEC) {
		return;
	}
	if (fRecFirst == 0) {
		uint64_t began;

		fRecFirst = now;
		absolutetime_to_nanoseconds(now, &began);
		header->began = began;
		IOLog("MiniIOMobileFramebuffer: the recording begins at %llu.%03llu s of the kernel's time (mach_absolute_time)\n",
		    began / NSEC_PER_SEC, began / NSEC_PER_MSEC % 1000);
	}
	absolutetime_to_nanoseconds(now - fRecFirst, &since_start);
	frame_size = sizeof(*frame) + (uint64_t) header->width * header->height * 3;
	if (since_start > (uint64_t) gRecSeconds * NSEC_PER_SEC || (fRecUsed + frame_size > fRecSize && !gRecRing)) {
		fRecDone = true;
		IOLog("MiniIOMobileFramebuffer: recording finished: %u frames, %llu MB\n", header->frames, fRecUsed >> 20);
		return;
	}
	if (fRecUsed + frame_size > fRecSize) {
		/* (rec_ring) round again: over the oldest, which is the next one */
		fRecUsed = sizeof(*header);
		fRecWrapped = true;
	}
	frame = (struct rec_frame *) (fRecBase + fRecUsed);
	frame->nanoseconds = since_start;
	to = (uint8_t *) (frame + 1);
	for (uint32_t y = 0; y < header->height; y++) {
		const uint32_t * from = (const uint32_t *) (s->pixels() + (size_t) (y * REC_STEP + 1) * s->info.bytesPerRow);

		for (uint32_t x = 0; x < header->width; x++) {
			uint32_t pixel = from[x * REC_STEP + 1];        /* B G R A in memory */

			*to++ = (uint8_t) (pixel >> 16);
			*to++ = (uint8_t) (pixel >> 8);
			*to++ = (uint8_t) pixel;
		}
	}
	fRecUsed += frame_size;
	if (!fRecWrapped) {
		header->frames++;
		loader_recording[1] = fRecUsed;
	} else {
		/* the memory full of frames: all of them are handed over, from the one after this */
		header->oldest = (uint32_t) ((fRecUsed - sizeof(*header)) / frame_size);
		if (header->oldest >= header->frames) {
			header->oldest = 0;
		}
		loader_recording[1] = sizeof(*header) + (uint64_t) header->frames * frame_size;
	}
}

MiniIOSurface *
IOMobileFramebuffer::defaultSurface(void)
{
	IOLockLock(fLock);
	if (fDefaultSurface == NULL) {
		fDefaultSurface = MiniIOSurfaceCreateSimple(fWidth, fHeight, FOURCC('B', 'G', 'R', 'A'));
	}
	IOLockUnlock(fLock);
	return fDefaultSurface;
}

/*
 * Two pixels mixed: `w` of 256 of the second. Two of the four channels at a time, in one word.
 */
static inline uint32_t
blend(uint32_t a, uint32_t b, uint32_t w)
{
	uint32_t rb = ((a & 0xff00ff) * (256 - w) + (b & 0xff00ff) * w) >> 8 & 0xff00ff;
	uint32_t ga = ((a >> 8 & 0xff00ff) * (256 - w) + (b >> 8 & 0xff00ff) * w) & 0xff00ff00;

	return rb | ga;
}

/*
 * Where the middle of the `i`th of `out` pixels falls among `in` of them, in 256ths of a pixel,
 * kept within the first and the last.
 */
static inline int64_t
sample_at(int64_t i, int64_t in, int64_t out)
{
	int64_t at = ((2 * i + 1) * in - out) * 128 / out;

	return at < 0 ? 0 : at > (in - 1) * 256 ? (in - 1) * 256 : at;
}

/*
 * The rows of one layer, from `y0` to `y1` (panel rows), as drawLayer() has worked them out:
 * scaling a whole frame takes one processor some 9 ms, so with boot-arg fb_threads=N it is shared
 * out between N of them, each with rows of its own and a row of blending of its own.
 */
struct RowJob {
	MiniVideoFrame  video;
	const int32_t * cover;
	const uint8_t * pixels;
	uint32_t        stride;
	int32_t         sx, sy, sw, sh, px0, py0, px1, py1, cx0, cx1;
	bool            filter, unscaled, half, trackBands, rgba, over;

	uint32_t panelColor(uint32_t pixel) const
	{
		return rgba ? (pixel & 0xff00ff00u) | ((pixel & 0xffu) << 16) | ((pixel >> 16) & 0xffu) : pixel;
	}

	void store(uint32_t &dst, uint32_t pixel) const
	{
		uint32_t src = panelColor(pixel), alpha = src >> 24;
		if (!over || alpha == 255) {
			dst = src;
			return;
		}
		if (!alpha) return;
		uint32_t result = 0;
		for (unsigned shift = 0; shift < 32; shift += 8) {
			uint32_t value = ((src >> shift) & 255) + (((dst >> shift) & 255) * (255 - alpha) + 127) / 255;
			result |= (value > 255 ? 255 : value) << shift;
		}
		dst = result;
	}
};

void
IOMobileFramebuffer::drawRow(const RowJob *job, int32_t y, uint32_t *to, uint32_t *blendRow)
{
	const uint8_t * pixels = job->pixels;
	uint32_t stride = job->stride;
	int32_t sx = job->sx, sy = job->sy, sw = job->sw, sh = job->sh;
	int32_t px0 = job->px0, py0 = job->py0, px1 = job->px1, py1 = job->py1, cx0 = job->cx0, cx1 = job->cx1;
	bool filter = job->filter;

	const uint32_t *from;
	if (job->video.luma) {
		if (!filter) {
			uint32_t row = sy + (int64_t)(y - py0) * sh / (py1 - py0);
			for (int32_t x = cx0; x < cx1; x++) to[x] = job->video.pixel(fColumn[x], row);
			return;
		}
		int64_t at = sample_at(y - py0, sh, py1 - py0);
		uint32_t row = sy + (at >> 8), weight = at & 255;
		uint32_t last = fColumn[cx1 - 1] + (fColumnWeight[cx1 - 1] != 0);
		for (uint32_t c = fColumn[cx0]; c <= last; c++) {
			uint32_t upper = job->video.pixel(sx + c, row);
			blendRow[c] = weight ? blend(upper, job->video.pixel(sx + c, row + 1), weight) : upper;
		}
		from = blendRow;
	} else if (job->unscaled) {
		/* not scaled at all */
		from = (const uint32_t *)(pixels + (size_t)(sy + y - py0) * stride) + sx;
		if (job->rgba || job->over) {
			for (int32_t x = 0; x < sw; x++) job->store(to[px0 + x], from[x]);
		} else {
			memcpy(to + px0, from, (size_t)sw * 4);
		}
		return;
	} else if (job->half) {
		from = (const uint32_t *) (pixels + (size_t) (sy + 2 * (y - py0)) * stride) + sx;
		for (int32_t x = px0; x < px1; x++) {
			job->store(to[x], from[2 * (x - px0)]);
		}
		return;
	} else if (filter) {
		int64_t at = sample_at(y - py0, sh, py1 - py0);
		uint32_t row = (uint32_t) (at >> 8), weight = (uint32_t) (at & 255);
		const uint32_t * upper = (const uint32_t *) (pixels + (size_t) (sy + row) * stride) + sx;

		if (weight == 0 || row + 1 >= (uint32_t) sh) {
			from = upper;
		} else {
			const uint32_t * lower = (const uint32_t *) (pixels + (size_t) (sy + row + 1) * stride) + sx;
			uint32_t first = fColumn[cx0], last = fColumn[cx1 - 1] + 1 < (uint32_t) sw ? fColumn[cx1 - 1] + 1 : fColumn[cx1 - 1];

			uint32_t * __restrict mixed = blendRow;

			for (uint32_t c = first; c <= last; c++) {
				uint32_t a = upper[c], b = lower[c];

				mixed[c] = a == b ? a : blend(a, b, weight);           /* (most of a screen is the same as next to it) */
			}
			from = blendRow;
		}
	} else {
		from = (const uint32_t *) (pixels + (size_t) (sy + (int64_t) (y - py0) * sh / (py1 - py0)) * stride);
	}
	if (fDiff) {
		for (int32_t x = cx0; x < cx1; x++) {
			uint32_t value = filter ? blend(from[fColumn[x]], from[fColumn[x] + (fColumnWeight[x] != 0)], fColumnWeight[x]) :
			    from[fColumn[x]];

			if (to[x] != job->panelColor(value)) {
				fDiffPixels++;
				fDiffLeft = (uint32_t) x < fDiffLeft ? (uint32_t) x : fDiffLeft;
				fDiffRight = (uint32_t) x > fDiffRight ? (uint32_t) x : fDiffRight;
				fDiffTop = (uint32_t) y < fDiffTop ? (uint32_t) y : fDiffTop;
				fDiffBottom = (uint32_t) y > fDiffBottom ? (uint32_t) y : fDiffBottom;
			}
		}
	}
	if (filter) {
		const uint32_t * __restrict column = fColumn + cx0;
		const uint16_t * __restrict weights = fColumnWeight + cx0;
		uint32_t * __restrict out = to + cx0;

		for (uint32_t i = 0, n = (uint32_t) (cx1 - cx0); i < n; i++) {
			uint32_t c = column[i], w = weights[i], a = from[c];

			job->store(out[i], w == 0 || a == from[c + 1] ? a : blend(a, from[c + 1], w));
		}
	} else {
		for (int32_t x = cx0; x < cx1; x++) {
			job->store(to[x], from[fColumn[x]]);
		}
	}
}

static bool
samePanelRow(const uint32_t *a, const uint32_t *b, unsigned count)
{
	while (count >= 4) {
		if ((a[0] ^ b[0]) | (a[1] ^ b[1]) | (a[2] ^ b[2]) | (a[3] ^ b[3])) return false;
		a += 4;
		b += 4;
		count -= 4;
	}
	for (unsigned i = 0; i < count; i++) if (a[i] != b[i]) return false;
	return true;
}

void
IOMobileFramebuffer::drawRows(const RowJob *job, int32_t y0, int32_t y1, uint32_t *blendRow, unsigned worker)
{
	if (y0 < 0) y0 = 0;
	if (y1 > (int32_t)fPanelHeight) y1 = (int32_t)fPanelHeight;
	if (job->video.luma) {
		MiniVideoFrame::visibleRows(*job, job->cover, y0, y1, [&](const RowJob &part, int32_t first, int32_t end) {
			if (!part.filter && (part.sw < part.px1 - part.px0 || part.sh < part.py1 - part.py0)) {
				part.video.nearestRows(part, fColumn, fBase, fRowBytes, first, end);
			} else {
				for (int32_t y = first; y < end; y++)
					drawRow(&part, y, (uint32_t *)(fBase + (size_t)y * fRowBytes), blendRow);
			}
		});
		return;
	}
	if (!job->trackBands) {
		for (int32_t y = y0; y < y1; y++)
			drawRow(job, y, (uint32_t *)(fBase + (size_t)y * fRowBytes), blendRow);
		return;
	}
	uint32_t *row = fApkRows[fPanelHeight + worker];
	size_t bytes = (size_t)fPanelWidth * 4;
	unsigned bandHeight = hakios_apk_band_height(fPanelHeight), last = HAKIOS_APKGPU_BANDS;
	for (int32_t y = y0; y < y1; y++) {
		uint32_t *previous = fApkRows[y];
		drawRow(job, y, row, blendRow);
		if (fApkBandsValid && samePanelRow(previous, row, fPanelWidth)) continue;
		memcpy(fBase + (size_t)y * fRowBytes, row, bytes);
		fApkRows[y] = row;
		row = previous;
		unsigned band = (unsigned)y / bandHeight;
		if (last != band) {
			__atomic_store_n(&fApkBands[band], fApkBandSerial, __ATOMIC_RELAXED);
			last = band;
		}
	}
	fApkRows[fPanelHeight + worker] = row;
}

/* A helper of the scaling (fb_threads): waits for rows to do, does them, says so. */
void
IOMobileFramebuffer::helperMain(void * self, wait_result_t result __unused)
{
	IOMobileFramebuffer * fb = (IOMobileFramebuffer *) self;
	unsigned index;
	uint64_t done = 0;

	IOLockLock(fb->fHelperLock);
	index = fb->fHelpersStarted++;
	IOLockUnlock(fb->fHelperLock);
	for (;;) {
		const RowJob * job;
		int32_t rows, y0, y1;
		uint32_t * blend;

		IOLockLock(fb->fHelperLock);
		while (fb->fHelperGeneration == done) {
			IOLockSleep(fb->fHelperLock, &fb->fHelperGeneration, THREAD_UNINT);
		}
		done = fb->fHelperGeneration;
		job = fb->fHelperJob;
		IOLockUnlock(fb->fHelperLock);
		/* share index + 1 of fThreads (the presenter takes share 0) */
		rows = job->py1 - job->py0;
		y0 = job->py0 + (int32_t) ((int64_t) rows * (index + 1) / fb->fThreads);
		y1 = job->py0 + (int32_t) ((int64_t) rows * (index + 2) / fb->fThreads);
		blend = fb->fHelperBlend[index];
		fb->drawRows(job, y0, y1, blend, index + 1);
		IOLockLock(fb->fHelperLock);
		fb->fHelpersBusy--;
		if (fb->fHelpersBusy == 0) {
			IOLockWakeup(fb->fHelperLock, &fb->fHelpersBusy, true);
		}
		IOLockUnlock(fb->fHelperLock);
	}
}

/*
 * Put a rectangle of a 32-bit surface on the screen. `dst` is in display coordinates; the
 * panel may be of another size, and the layer itself may be scaled: both are done in one
 * step, bilinear (or nearest neighbour: fb_filter=0).
 */
void
IOMobileFramebuffer::drawLayer(MiniIOSurface * s, const int32_t * src, const int32_t * dst, bool trackBands, bool over,
    const int32_t *cover)
{
	int32_t sx = src[0], sy = src[1], sw = src[2], sh = src[3];
	int32_t dx = dst[0], dy = dst[1], dw = dst[2], dh = dst[3];
	int32_t px0, py0, px1, py1, cx0, cx1;
	bool filter = gFilter != 0;
	RowJob job = {};
	if (s->info.planeCount && !s->videoFrame(&job.video)) return;

	if (sw <= 0 || sh <= 0) {
		sx = sy = 0;
		sw = (int32_t) s->info.width;
		sh = (int32_t) s->info.height;
	}
	if (dw <= 0 || dh <= 0) {
		dx = dy = 0;
		dw = (int32_t) fWidth;
		dh = (int32_t) fHeight;
	}
	if (sx < 0 || sy < 0 || (int64_t)sx + sw > s->info.width || (int64_t)sy + sh > s->info.height) {
		return;
	}
	/* the rectangle on the panel */
	px0 = (int32_t) ((int64_t) dx * fPanelWidth / fWidth);
	py0 = (int32_t) ((int64_t) dy * fPanelHeight / fHeight);
	px1 = (int32_t) (((int64_t) dx + dw) * fPanelWidth / fWidth);
	py1 = (int32_t) (((int64_t) dy + dh) * fPanelHeight / fHeight);
	if (px1 <= px0 || py1 <= py0 || px1 <= 0 || py1 <= 0 || px0 >= (int32_t)fPanelWidth || py0 >= (int32_t)fPanelHeight) {
		return;
	}
	/* (blending, a row of the picture mixed from two: room for it, for every one who draws rows) */
	if (filter && fBlendRowSize < (uint32_t) sw) {
		if (fBlendRow != NULL) {
			IODelete(fBlendRow, uint32_t, fBlendRowSize);
		}
		for (unsigned i = 0; i + 1 < fThreads; i++) {
			if (fHelperBlend[i] != NULL) {
				IODelete(fHelperBlend[i], uint32_t, fBlendRowSize);
			}
		}
		fBlendRowSize = (uint32_t) sw;
		fBlendRow = IONew(uint32_t, fBlendRowSize);
		for (unsigned i = 0; i + 1 < fThreads; i++) {
			fHelperBlend[i] = IONew(uint32_t, fBlendRowSize);
			if (fHelperBlend[i] == NULL && fBlendRow != NULL) {
				IODelete(fBlendRow, uint32_t, fBlendRowSize);
				fBlendRow = NULL;
			}
		}
		if (fBlendRow == NULL) {
			fBlendRowSize = 0;
		}
	}
	filter = filter && fBlendRow != NULL;
	/* which pixel of a source row each pixel of a panel row takes: worked out once, not 2.6 million times */
	cx0 = px0 < 0 ? 0 : px0;
	cx1 = (uint32_t) px1 > fPanelWidth ? (int32_t) fPanelWidth : px1;
	for (int32_t x = cx0; x < cx1; x++) {
		if (filter) {
			int64_t at = sample_at(x - px0, sw, px1 - px0);

			fColumn[x] = (uint32_t) (at >> 8);              /* (in the blended row: from sx on) */
			fColumnWeight[x] = (uint16_t) (fColumn[x] + 1 < (uint32_t) sw ? at & 255 : 0);
		} else {
			fColumn[x] = (uint32_t) (sx + (int64_t) (x - px0) * sw / (px1 - px0));
		}
	}
	job.pixels = s->pixels();
	job.rgba = s->info.pixelFormat == FOURCC('R', 'G', 'B', 'A');
	job.stride = s->info.bytesPerRow;
	job.sx = sx;
	job.sy = sy;
	job.sw = sw;
	job.sh = sh;
	job.px0 = px0;
	job.py0 = py0;
	job.px1 = px1;
	job.py1 = py1;
	job.cx0 = cx0;
	job.cx1 = cx1;
	job.filter = filter;
	job.trackBands = trackBands;
	job.over = over;
	job.cover = cover;
	job.unscaled = px1 - px0 == sw && py1 - py0 == sh && px0 >= 0 && (uint32_t) px1 <= fPanelWidth;
	job.half = !filter && !fDiff && px0 == cx0 && px1 == cx1 &&
	    sw == 2 * (px1 - px0) - 1 && sh == 2 * (py1 - py0);
	if (fThreads <= 1 || fDiff || fHelpersStarted + 1 < fThreads) {
		drawRows(&job, py0, py1, fBlendRow, 0);
		return;
	}
	/* shared out: the helpers take their rows, this thread the first share, then waits for them */
	IOLockLock(fHelperLock);
	fHelperJob = &job;
	fHelpersBusy = fThreads - 1;
	fHelperGeneration++;
	IOLockWakeup(fHelperLock, &fHelperGeneration, false);
	IOLockUnlock(fHelperLock);
	drawRows(&job, py0, py0 + (int32_t) ((int64_t) (py1 - py0) / fThreads), fBlendRow, 0);
	IOLockLock(fHelperLock);
	while (fHelpersBusy != 0) {
		IOLockSleep(fHelperLock, &fHelpersBusy, THREAD_UNINT);
	}
	IOLockUnlock(fHelperLock);
}

/*
 * How evenly the frames of the last seconds came: how many followed the one before within the
 * time of one refresh at 120, 60, 40 and 30 a second, and the times half and 95 in 100 of them
 * stayed under. With the lock held.
 */
void
IOMobileFramebuffer::reportFrameTimes(void)
{
	static const uint32_t limits[] = { 10, 18, 26, 35, FRAME_TIMES + 1 };
	uint32_t within[sizeof(limits) / sizeof(limits[0])] = { 0 }, total = 0, sum = 0, half = 0, most = 0;

	for (uint32_t ms = 0; ms <= FRAME_TIMES; ms++) {
		for (uint32_t i = 0; i < sizeof(limits) / sizeof(limits[0]); i++) {
			if (ms < limits[i]) {
				within[i] += fFrameTimes[ms];
				break;
			}
		}
		total += fFrameTimes[ms];
	}
	for (uint32_t ms = 0; ms <= FRAME_TIMES && total != 0; ms++) {
		sum += fFrameTimes[ms];
		if (half == 0 && 2 * sum >= total) {
			half = ms + 1;
		}
		if (most == 0 && 100 * sum >= 95 * total) {
			most = ms + 1;
		}
	}
	if (total != 0) {
		IOLog("MiniIOMobileFramebuffer: from one frame to the next: %u times under 10 ms, %u under 18, %u under 26, %u under 35, "
		    "%u longer (the longest %u ms); half under %u ms, 95 in 100 under %u ms; %u pauses\n", within[0], within[1],
		    within[2], within[3], within[4], fFrameLongest, half, most, fFramePauses);
	}
	bzero(fFrameTimes, sizeof(fFrameTimes));
	fFramePauses = fFrameLongest = 0;
}

/* SwapEnd: the swap is handed to the thread that puts frames on the panel, as soon as that has no other waiting. */
IOReturn
IOMobileFramebuffer::present(const uint8_t *swap, SwapReceipt *receipts)
{
	AbsoluteTime deadline;

	uint64_t now = mach_absolute_time(), period, pause;

	/* (a frame that is late on the panel was late here already, or it was not: for telling whose it is) */
	period = refreshPeriod() * 5 / 4;
	nanoseconds_to_absolutetime(FRAME_PAUSE * NSEC_PER_MSEC, &pause);
	clock_interval_to_deadline(SWAP_HELD_MS, kMillisecondScale, &deadline);
	if (gTouchLat) {
		hakios_tl("tl: s %u at %llu\n", swapWord(swap, SWAP_ID), micros(now));
	}
	IOLockLock(fSwapLock);
	fStatSwapsLate += fSwapTime != 0 && now - fSwapTime > period && now - fSwapTime < pause;
	fSwapTime = now;
	fStatHeld += fSwapsWaiting >= swapQueue();
	while (fSwapsWaiting >= swapQueue()) {
		if (IOLockSleepDeadline(fSwapLock, &fSwapsWaiting, deadline, THREAD_UNINT) == THREAD_TIMED_OUT &&
		    fSwapsWaiting >= swapQueue()) {
			fStatLost++;                    /* (the GPU has stopped answering: the frame before is waiting for it) */
			IOLockUnlock(fSwapLock);
			return kIOReturnTimeout;
		}
	}
	unsigned slot = (fSwapFirst + fSwapsWaiting) % SWAP_QUEUE;

	memcpy(fSwap[slot], swap, SWAP_SIZE);
	for (unsigned layer = 0; layer < SWAP_LAYERS; layer++) {
		uint32_t sid = swapWord(swap, SWAP_SURFACE(layer));

		MiniIOSurface *s = sid != 0 ? MiniIOSurfaceCopy(sid) : NULL;
		fSwapSurfaces[slot][layer] = s;
		if (fDrawCtrl) {
			fSwapContent[slot][layer] = s && s->apkContent.texture &&
			    s->apkContent.seed == s->shared()->seed ? s->apkContent : MiniApkSurfaceContent{};
		}
	}
	fSwapsWaiting++;
	++fSubmitted;
	receipts[fSubmitted % (SWAP_QUEUE + 1)] = {fSubmitted, swapWord(swap, SWAP_ID)};
	IOLockWakeup(fSwapLock, fSwap, true);
	IOLockUnlock(fSwapLock);
	return kIOReturnSuccess;
}

IOReturn
IOMobileFramebuffer::waitForSwap(uint32_t id, const SwapReceipt *receipts)
{
	AbsoluteTime deadline;
	clock_interval_to_deadline(5000, kMillisecondScale, &deadline);
	IOLockLock(fSwapLock);
	uint64_t target = 0;
	for (unsigned i = 0; i <= SWAP_QUEUE; ++i) {
		if (receipts[i].id == id && receipts[i].ticket > target) target = receipts[i].ticket;
	}
	while (target > fCompleted) {
		if (IOLockSleepDeadline(fSwapLock, &fCompleted, deadline, THREAD_UNINT) == THREAD_TIMED_OUT &&
		    target > fCompleted) {
			IOLockUnlock(fSwapLock);
			return kIOReturnTimeout;
		}
	}
	IOLockUnlock(fSwapLock);
	return kIOReturnSuccess;
}

void
IOMobileFramebuffer::presenterMain(void * self, wait_result_t result __unused)
{
	((IOMobileFramebuffer *) self)->presenter();
}

void
IOMobileFramebuffer::presenter(void)
{
	static uint8_t swap[SWAP_SIZE];         /* (one thread) */
	MiniIOSurface * surfaces[SWAP_LAYERS];
	MiniApkSurfaceContent content[SWAP_LAYERS];

	for (;;) {
		IOLockLock(fSwapLock);
		while (fSwapsWaiting == 0) {
			IOLockSleep(fSwapLock, fSwap, THREAD_UNINT);
		}
		memcpy(swap, fSwap[fSwapFirst], SWAP_SIZE);
		memcpy(surfaces, fSwapSurfaces[fSwapFirst], sizeof(surfaces));
		if (fDrawCtrl) memcpy(content, fSwapContent[fSwapFirst], sizeof(content));
		IOLockUnlock(fSwapLock);
		show(swap, surfaces, content);
		IOLockLock(fSwapLock);
		++fCompleted;
		IOLockWakeup(fSwapLock, &fCompleted, false);
		IOLockUnlock(fSwapLock);
		for (unsigned layer = 0; layer < SWAP_LAYERS; layer++) {
			if (surfaces[layer] != NULL) {
				MiniIOSurfaceDrop(surfaces[layer]);
			}
		}
		MiniIOSurfaceClearKept();               /* (the next frame is some milliseconds away) */
	}
}

/*
 * virtio-hakios for the frame that is already in the boot framebuffer.
 * Addresses match HKGPU_XNU_* in xnuloader/bootstub/hkgpu.h.
 * The doorbell page is stage-1 mapped and stage-2 unmapped, so the store exits once.
 */
#define HKGPU_CTRL_PA   0x4f000000UL
#define HKGPU_RING_PA   0x4f010000UL
#define HKGPU_RING_SIZE 0xF0000u
#define HKGPU_PAGE      16384u
#define HKGPU_BELL_PA   0x4f100000UL
#define HKGPU_CREATE    1u
#define HKGPU_FRAME_END 7u

extern "C" vm_offset_t ml_io_map(vm_offset_t phys_addr, vm_size_t size);
extern "C" vm_offset_t ml_io_map_wcomb(vm_offset_t phys_addr, vm_size_t size);
extern "C" uint64_t kvtophys(vm_offset_t va);

struct hkgpu_ctrl {
	volatile uint32_t version;
	volatile uint32_t features;
	volatile uint32_t prod;
	volatile uint32_t cons;
	volatile uint32_t completed_frame;
	volatile uint32_t front_surface;
	volatile uint32_t create_seq;
	volatile uint32_t create_status;
	volatile uint64_t create_ipa;
	volatile uint64_t vsync_cntvct;
	volatile uint64_t epoch_host_ns;
	volatile uint64_t epoch_cntvct;
	volatile uint64_t doorbell;
};

static struct hkgpu_ctrl *gGpuCtrl;
static uint8_t *gGpuRing;
static uint32_t *gGpuBell;
static uint64_t gGpuSeq;
static uint64_t gGpuFbPhys;
static bool gGpuReady;
static uint32_t gGpuKnown[32];
static unsigned gGpuKnownCount;
static unsigned gGpuCopied;

static int
hkgpu_append(uint32_t op, const void *payload, uint32_t bytes);

static void
hkgpu_init(uint64_t fb_phys)
{
	gGpuCtrl = (struct hkgpu_ctrl *)ml_io_map_wcomb(HKGPU_CTRL_PA, 4096);
	gGpuRing = (uint8_t *)ml_io_map_wcomb(HKGPU_RING_PA, HKGPU_RING_SIZE);
	gGpuBell = (uint32_t *)ml_io_map(HKGPU_BELL_PA, 4096);
	if (gGpuCtrl == NULL || gGpuRing == NULL || gGpuBell == NULL) {
		IOLog("MiniIOMobileFramebuffer: virtio-hakios map failed\n");
		return;
	}
	gGpuFbPhys = fb_phys;
	gGpuCtrl->version = 1;
	gGpuReady = true;
	IOLog("MiniIOMobileFramebuffer: virtio-hakios framebuffer phys %#llx\n", fb_phys);
}

static int
hkgpu_append(uint32_t op, const void *payload, uint32_t bytes)
{
	uint32_t padded = (bytes + 7u) & ~7u;
	uint32_t prod = gGpuCtrl->prod;
	uint8_t *dst;
	uint64_t seq;

	if (prod + 16u + padded > HKGPU_RING_SIZE) {
		IOLog("MiniIOMobileFramebuffer: virtio-hakios ring full at %u\n", prod);
		return 0;
	}
	dst = gGpuRing + prod;
	seq = ++gGpuSeq;
	memcpy(dst, &op, 4);
	memcpy(dst + 4, &padded, 4);
	memcpy(dst + 8, &seq, 8);
	if (bytes != 0) {
		memcpy(dst + 16, payload, bytes);
	}
	if (padded > bytes) {
		bzero(dst + 16 + bytes, padded - bytes);
	}
	__asm__ volatile("dmb ish" ::: "memory");
	gGpuCtrl->prod = prod + 16u + padded;
	return 1;
}

/* The surface's own pages, so the host reads them and the boot framebuffer is not written. */
static int
hkgpu_create_surface(MiniIOSurface *surface)
{
	const uint64_t imageBytes = (uint64_t)surface->info.bytesPerRow * surface->info.height;
	if (surface->info.offset > surface->info.allocSize || imageBytes > surface->info.allocSize - surface->info.offset) {
		return 0;
	}
	uint8_t *pixels = surface->pixels();
	uint8_t *base = (uint8_t *)((uintptr_t)pixels & ~(uintptr_t)(HKGPU_PAGE - 1));
	uint32_t skip = (uint32_t)(pixels - base);
	uint32_t span = skip + (uint32_t)imageBytes;
	uint32_t npages = (span + HKGPU_PAGE - 1) / HKGPU_PAGE;
	uint32_t bytes = 40 + npages * 8;
	uint32_t *hdr;
	uint64_t *pages;
	static uint8_t buf[40 + 1024 * 8];
	unsigned i;

	if (npages == 0 || npages > 1024 || bytes > sizeof(buf)) {
		return 0;
	}
	bzero(buf, bytes);
	hdr = (uint32_t *)buf;
	hdr[0] = surface->sid;
	hdr[1] = surface->info.width;
	hdr[2] = surface->info.height;
	hdr[3] = surface->info.pixelFormat;
	hdr[4] = 1;
	hdr[5] = 0;
	hdr[6] = surface->info.bytesPerRow;
	hdr[7] = skip;
	hdr[8] = npages;
	pages = (uint64_t *)(buf + 40);
	for (i = 0; i < npages; i++) {
		pages[i] = kvtophys((vm_offset_t)(base + (size_t)i * HKGPU_PAGE));
		if (pages[i] == 0) {
			return 0;
		}
	}
	gGpuCtrl->create_ipa = pages[0] + skip;
	if (!hkgpu_append(HKGPU_CREATE, buf, bytes)) {
		return 0;
	}
	if (gGpuKnownCount < 32) {
		gGpuKnown[gGpuKnownCount++] = surface->sid;
	}
	IOLog("MiniIOMobileFramebuffer: virtio-hakios surface %u %ux%u stride %u pages %u\n",
	    surface->sid, surface->info.width, surface->info.height, surface->info.bytesPerRow, npages);
	return 1;
}

static int
hkgpu_known(uint32_t sid)
{
	unsigned i;

	for (i = 0; i < gGpuKnownCount; i++) {
		if (gGpuKnown[i] == sid) {
			return 1;
		}
	}
	return 0;
}

/* 1: the host has this frame, so the boot framebuffer is left alone. */
static int
hkgpu_frame(MiniIOSurface *surface, uint32_t frame_id)
{
	uint64_t bell_va;
	uint32_t end[2];
	uint32_t id = frame_id;

	if (surface != NULL && !hkgpu_known(surface->sid) && !hkgpu_create_surface(surface)) {
		gGpuCopied++;
		return 0;
	}
	end[0] = frame_id;
	end[1] = surface != NULL ? surface->sid : 0;
	if (!hkgpu_append(HKGPU_FRAME_END, end, sizeof(end))) {
		gGpuCopied++;
		return 0;
	}
	gGpuCtrl->doorbell++;
	__asm__ volatile("dsb sy" ::: "memory");
	bell_va = (uint64_t)gGpuBell;
	__asm__ volatile("str %w1, [%0]" :: "r"(bell_va), "r"(id) : "memory");
	return 1;
}

void
IOMobileFramebuffer::kickGpu(void)
{
	if (!fGpuNotify) return;
	__asm__ volatile("dsb oshst" ::: "memory");
	*fGpuNotify = HAKIOS_APKGPU_WAKE_BYTE;
}

void
IOMobileFramebuffer::updateApkLayers(const uint8_t *swap, MiniIOSurface **surfaces, const MiniApkSurfaceContent *content)
{
	uint32_t changed = swapWord(swap, SWAP_LAYERS_SET) | swapWord(swap, SWAP_LAYERS_CLEARED);
	for (unsigned i = 0; i < SWAP_LAYERS; i++) {
		if (!swapWord(swap, SWAP_SURFACE(i)) && !(changed & (1u << i))) continue;
		if (fApkSurface[i] != surfaces[i]) {
			MiniIOSurface *next = surfaces[i] ? MiniIOSurfaceCopy(surfaces[i]->sid) : NULL;
			MiniIOSurfaceDrop(fApkSurface[i]);
			fApkSurface[i] = next;
		}
		memcpy(fApkSource[i], swap + SWAP_SOURCE(i), sizeof(fApkSource[i]));
		memcpy(fApkDest[i], swap + SWAP_DEST(i), sizeof(fApkDest[i]));
		fApkContent[i] = content ? content[i] : MiniApkSurfaceContent{};
		fApkVersion[i]++;
	}
}

void
IOMobileFramebuffer::prepareApkScene(struct hakios_apk_scene *scene, bool video)
{
	scene->sequence = ++fDrawSequence;
	scene->generation = fDrawCtrl ? __atomic_load_n(fDrawCtrl + HAKIOS_APKGPU_GENERATION_OFFSET / 4, __ATOMIC_ACQUIRE) : 0;
	scene->width = fPanelWidth;
	scene->height = fPanelHeight;
	scene->linear = gFilter != 0;
	for (unsigned i = 0; i < SWAP_LAYERS; i++) {
		MiniIOSurface *s = fApkSurface[i];
		const auto &content = fApkContent[i];
		if (content.texture && content.generation != scene->generation) continue;
		if (!s) continue;
		if (s->info.planeCount) {
			if (!video || !s->videoFrame(nullptr)) continue;
		} else if (s->info.bytesPerElement != 4 || !s->info.width || !s->info.height ||
		    s->info.width > 16384 || s->info.height > 16384 || s->info.bytesPerRow < s->info.width * 4 ||
		    s->info.offset > s->info.allocSize || (uint64_t)s->info.bytesPerRow * (s->info.height - 1) +
		    s->info.width * 4 > s->info.allocSize - s->info.offset) continue;
		auto &l = scene->layers[i];
		memcpy(l.source, fApkSource[i], sizeof(l.source));
		if (l.source[2] <= 0 || l.source[3] <= 0) {
			l.source[0] = l.source[1] = 0;
			l.source[2] = s->info.width;
			l.source[3] = s->info.height;
		}
		if (l.source[0] < 0 || l.source[1] < 0 || (int64_t)l.source[0] + l.source[2] > s->info.width ||
		    (int64_t)l.source[1] + l.source[3] > s->info.height) continue;
		int32_t *d = fApkDest[i];
		bool full = d[2] <= 0 || d[3] <= 0;
		int64_t x0 = full ? 0 : (int64_t)d[0] * fPanelWidth / fWidth;
		int64_t y0 = full ? 0 : (int64_t)d[1] * fPanelHeight / fHeight;
		int64_t x1 = full ? fPanelWidth : ((int64_t)d[0] + d[2]) * fPanelWidth / fWidth;
		int64_t y1 = full ? fPanelHeight : ((int64_t)d[1] + d[3]) * fPanelHeight / fHeight;
		if (x0 >= fPanelWidth || y0 >= fPanelHeight || x1 <= 0 || y1 <= 0 || x1 <= x0 || y1 <= y0 ||
		    x0 < -0x100000 || y0 < -0x100000 || x1 > 0x100000 || y1 > 0x100000) continue;
		l.destination[0] = (int32_t)x0;
		l.destination[1] = (int32_t)y0;
		l.destination[2] = (int32_t)(x1 - x0);
		l.destination[3] = (int32_t)(y1 - y0);
		l.surface = s->sid;
		l.width = s->info.width;
		l.height = s->info.height;
		l.version = fApkVersion[i];
		l.texture = content.texture;
		l.ticket = content.ticket;
	}
}

unsigned
IOMobileFramebuffer::selectApkBandPlane(const struct hakios_apk_scene &scene)
{
	if (fDiff || fPanelWidth > 4096 || fPanelHeight > 4096 ||
	    !(__atomic_load_n(fDrawCtrl + HAKIOS_APKGPU_HOST_CAPS_OFFSET / 4, __ATOMIC_ACQUIRE) & HAKIOS_APKGPU_BAND_CAP)) return 0;
	unsigned plane = 0;
	for (unsigned i = 0; i < SWAP_LAYERS; i++) {
		const auto &l = scene.layers[i];
		if (!l.surface || l.texture) continue;
		if (plane || l.destination[0] || l.destination[1] ||
		    (unsigned)l.destination[2] != fPanelWidth || (unsigned)l.destination[3] != fPanelHeight) return 0;
		plane = i + 1;
	}
	if (!plane) return 0;
	if (!fApkRows) {
		unsigned rows = fPanelHeight + fThreads;
		if (!fApkPanelCache) fApkPanelCache = IONew(uint32_t, (size_t)fPanelWidth * rows);
		if (!fApkPanelCache) return 0;
		fApkRows = IONew(uint32_t *, rows);
		if (!fApkRows) return 0;
		for (unsigned y = 0; y < rows; y++) fApkRows[y] = fApkPanelCache + (size_t)y * fPanelWidth;
	}
	++fApkBandSerial;
	return plane;
}

void
IOMobileFramebuffer::publishApkScene(struct hakios_apk_layer_channel *channel, const struct hakios_apk_scene *scene, bool direct)
{
	memcpy(&channel->scene, scene, sizeof(*scene));
	if (scene->band_plane) memcpy(channel->bands, fApkBands, sizeof(fApkBands));
	uint32_t front = scene->layers[0].surface;
	uint64_t *stamp = (uint64_t *)((uint8_t *)fDrawCtrl + HAKIOS_APKGPU_DIRECT_FRAME_OFFSET);
	__atomic_store_n(stamp, direct ? ((uint64_t)scene->sequence << 32) | front : 0, __ATOMIC_RELEASE);
	__atomic_store_n(fDrawCtrl + 5, front, __ATOMIC_RELAXED);
	__atomic_add_fetch(&channel->lock, 1, __ATOMIC_RELEASE);
	__atomic_store_n(fDrawCtrl + 6, scene->sequence, __ATOMIC_RELEASE);
	kickGpu();
	if (gApkLatency) IOLog("tl: apk_frame %u %llu\n", scene->sequence, micros(mach_absolute_time()));
}

/* A swap's surfaces onto the panel, once the GPU is done with them. */
void
IOMobileFramebuffer::show(const uint8_t * swap, MiniIOSurface ** surfaces, const MiniApkSurfaceContent *content)
{
	uint32_t set = swapWord(swap, SWAP_LAYERS_SET);
	const bool apk_gpu = fDrawCtrl != NULL && __atomic_load_n(fDrawCtrl + 1, __ATOMIC_ACQUIRE) == 0x484b474c;
	auto *channel = fDrawCtrl ? (struct hakios_apk_layer_channel *)((uint8_t *)fDrawCtrl + HAKIOS_APKGPU_LAYER_OFFSET) : NULL;
	const bool layered = apk_gpu && __atomic_load_n(&channel->client, __ATOMIC_ACQUIRE) == HAKIOS_APKGPU_LAYER_MAGIC &&
	    (__atomic_load_n(fDrawCtrl + HAKIOS_APKGPU_HOST_CAPS_OFFSET / 4, __ATOMIC_ACQUIRE) & HAKIOS_APKGPU_LAYER_CAP);
	struct hakios_apk_scene scene = {};
	bool directScene = false;
	const bool composite = gMetalScanout && !apk_gpu && !gHakiosGpu;
	if (channel || composite) updateApkLayers(swap, surfaces, composite ? nullptr : content);
	if (composite) prepareApkScene(&scene, true);
	if (layered) {
		prepareApkScene(&scene);
		auto &base = scene.layers[0];
		directScene = base.texture && !scene.layers[1].surface && !scene.layers[2].surface && !scene.layers[3].surface &&
		    base.source[0] == 0 && base.source[1] == 0 && (uint32_t)base.source[2] == base.width &&
		    (uint32_t)base.source[3] == base.height && base.destination[0] == 0 && base.destination[1] == 0 &&
		    (uint32_t)base.destination[2] == fPanelWidth && (uint32_t)base.destination[3] == fPanelHeight;
		if (directScene) {
			__atomic_add_fetch(&channel->lock, 1, __ATOMIC_SEQ_CST);
			publishApkScene(channel, &scene, true);
		}
	} else if (apk_gpu) {
		uint64_t submitted = gApkLatency ? micros(mach_absolute_time()) : 0;
		uint32_t front = swapWord(swap, SWAP_SURFACE(0));
		uint32_t changed = set | swapWord(swap, SWAP_LAYERS_CLEARED);
		for (unsigned layer = 1; layer < SWAP_LAYERS; layer++) {
			uint32_t bit = 1u << layer;
			if (swapWord(swap, SWAP_SURFACE(layer))) fApkExtraLayers |= bit;
			else if (changed & bit) fApkExtraLayers &= ~bit;
		}
		MiniIOSurface *base = surfaces[0];
		bool direct = base && !fApkExtraLayers && base->info.planeCount == 0 && base->info.bytesPerElement == 4 &&
		    fullSwapRect(swap, SWAP_SOURCE(0), base->info.width, base->info.height) &&
		    fullSwapRect(swap, SWAP_DEST(0), fWidth, fHeight);
		uint32_t sequence = ++fDrawSequence;
		uint64_t *directFrame = (uint64_t *)((uint8_t *)fDrawCtrl + HAKIOS_APKGPU_DIRECT_FRAME_OFFSET);
		__atomic_store_n(directFrame, direct ? ((uint64_t)sequence << 32) | front : 0, __ATOMIC_RELEASE);
		__atomic_store_n(fDrawCtrl + 5, front, __ATOMIC_RELAXED);
		__atomic_store_n(fDrawCtrl + 6, sequence, __ATOMIC_RELEASE);
		kickGpu();
		if (gApkLatency) IOLog("tl: apk_frame %u %llu\n", fDrawSequence, submitted);
	}
	const bool apk_gpu_drawing = apk_gpu && __atomic_load_n(fDrawCtrl + 4, __ATOMIC_ACQUIRE) != 0;
	uint64_t began = mach_absolute_time(), nanos, ready, shown, drawn;
	uint32_t layers = 0;
	MiniIOSurface * recorded = NULL;
	bool report, metalReady = true;
	uint64_t metalDeadline = 0;
	if (composite) clock_interval_to_deadline(SWAP_GPU_MS * SWAP_LAYERS, NSEC_PER_MSEC, &metalDeadline);
	for (unsigned layer = 0; layer < SWAP_LAYERS; layer++) {
		if (composite && metalReady && fApkSurface[layer] && !fApkSurface[layer]->waitForMetal(metalDeadline)) {
			metalReady = false;
			IOLog("MiniIOMobileFramebuffer: Metal write timeout on surface %u\n", fApkSurface[layer]->sid);
		}
		if (surfaces[layer] != NULL && !MiniIOSurfaceDrawn(surfaces[layer], SWAP_GPU_MS)) {
			IOLog("MiniIOMobileFramebuffer: swap %u: the GPU is not done with surface %u after %u ms; shown as it is\n",
			    swapWord(swap, SWAP_ID), swapWord(swap, SWAP_SURFACE(layer)), SWAP_GPU_MS);
		}
	}
	fStatWaiting += mach_absolute_time() - began;
	began = ready = mach_absolute_time();
	if (gOnTheBeat) {
		uint64_t period, aim, next;

		period = refreshPeriod();
		aim = period * 3 / 8;
		next = fReady;
		fReady = began;
		if (fBeat == 0 || began - next > period * 3 / 2) {
			fBeat = began;
		} else {
			for (next = fBeat + period; next < began; next += period) {
			}
			if (next - began > aim) {
				next -= (next - began - aim) / 8;
			} else {
				next += (aim - (next - began)) / 8;
			}
			clock_delay_until(next);
			fBeat = next;
			fStatOnBeat++;
			fStatBeatWait += mach_absolute_time() - began;
			began = mach_absolute_time();
		}
	}
	shown = began;
	/* its turn has come: the swap after it may be handed over */
	IOLockLock(fSwapLock);
	fSwapFirst = (fSwapFirst + 1) % SWAP_QUEUE;
	fSwapsWaiting--;
	IOLockWakeup(fSwapLock, &fSwapsWaiting, true);
	IOLockUnlock(fSwapLock);
	IOLockLock(fLock);
	if (fLastFrame != 0) {
		absolutetime_to_nanoseconds(began - fLastFrame, &nanos);
		nanos /= NSEC_PER_MSEC;
		if (nanos >= FRAME_PAUSE) {
			fFramePauses++;
		} else {
			fFrameTimes[nanos < FRAME_TIMES ? nanos : FRAME_TIMES]++;
			fFrameLongest = nanos > fFrameLongest ? (uint32_t) nanos : fFrameLongest;
		}
	}
	fLastFrame = began;
	if (layered && !directScene) __atomic_add_fetch(&channel->lock, 1, __ATOMIC_SEQ_CST);
	if (fScanout != NULL) {
		__atomic_store_n(fScanout + 1, ++fPanelSequence, __ATOMIC_RELAXED);
		__atomic_thread_fence(__ATOMIC_SEQ_CST);
	}
	report = fSwapsShown < 8;
	if (report) {
		IOLog("MiniIOMobileFramebuffer: swap %u (#%u): surfaces %u %u %u %u, layers set 0x%x cleared 0x%x\n",
		    swapWord(swap, SWAP_ID), fSwapsShown, swapWord(swap, SWAP_SURFACE(0)), swapWord(swap, SWAP_SURFACE(1)),
		    swapWord(swap, SWAP_SURFACE(2)), swapWord(swap, SWAP_SURFACE(3)), set, swapWord(swap, SWAP_LAYERS_CLEARED));
	}
	for (unsigned layer = 0; layer < SWAP_LAYERS; layer++) {
		uint32_t sid = swapWord(swap, SWAP_SURFACE(layer));
		int32_t src[4], dst[4];
		MiniIOSurface * s;

		layers |= sid != 0 ? 1u << layer : 0;
		/* the frames' surfaces: is it a few, in turn? */
		for (unsigned i = 0; layer == 0 && sid != 0 && i < 8; i++) {
			if (fStatSurfaces[i] == 0 || fStatSurfaces[i] == sid) {
				fStatSurfaces[i] = sid;
				break;
			}
		}
		if (sid == 0) {
			/* the bottom layer taken away: nothing is shown, the screen is black */
			if (!composite && !layered && layer == 0 && (set & 1) && fGraphics &&
			    !(gHakiosGpu && gGpuReady && hkgpu_frame(NULL, swapWord(swap, SWAP_ID)))) {
				for (uint32_t y = 0; y < fPanelHeight; y++) {
					volatile uint32_t *row = (volatile uint32_t *)(fBase + (size_t)y * fRowBytes);
					for (uint32_t x = 0; x < fPanelWidth; x++) row[x] = 0;
				}
			}
			continue;
		}
		memcpy(src, swap + SWAP_SOURCE(layer), sizeof(src));
		memcpy(dst, swap + SWAP_DEST(layer), sizeof(dst));
		s = surfaces[layer];
		if (report) {
			IOLog("MiniIOMobileFramebuffer: swap %u layer %u: surface %u%s (%ux%u '%c%c%c%c') "
			    "from %d,%d %dx%d to %d,%d %dx%d, layers set 0x%x\n", swapWord(swap, SWAP_ID), layer, sid,
			    s ? "" : " MISSING", s ? s->info.width : 0, s ? s->info.height : 0,
			    s ? (int) (s->info.pixelFormat >> 24 & 0xff) : '?', s ? (int) (s->info.pixelFormat >> 16 & 0xff) : '?',
			    s ? (int) (s->info.pixelFormat >> 8 & 0xff) : '?', s ? (int) (s->info.pixelFormat & 0xff) : '?',
			    src[0], src[1], src[2], src[3], dst[0], dst[1], dst[2], dst[3], set);
		}
		if (s == NULL) {
			continue;
		}
		const bool video = composite && s->info.planeCount && scene.layers[layer].surface;
		if (video || (s->info.bytesPerElement == 4 && s->info.planeCount == 0)) {
			int handed = 0;

			if (!fGraphics) {
				/* the first picture: the kernel's text console must stop drawing over it */
				fGraphics = true;
				PE_initialize_console(NULL, kPEGraphicsMode);
			}
			if (gHakiosGpu != 0 && layer == 0) {
				if (!gGpuReady) {
					uint64_t phys = 0;

					if (!PE_parse_boot_argn("fb_pa", &phys, sizeof(phys)) || phys == 0) {
						phys = kvtophys((vm_offset_t)fBase);
					}
					if (phys != 0) {
						hkgpu_init(phys);
					}
				}
				if (gGpuReady) {
					handed = hkgpu_frame(s, swapWord(swap, SWAP_ID));
				}
			}
			if (!composite && !layered && !handed && !(apk_gpu_drawing && layer == 0)) {
				drawLayer(s, src, dst);
			}
			if (layer == 0 && !video) {
				recorded = s;   /* (recorded once the frame is in the panel's memory: see below) */
			}
		}
	}
	if (composite && fGraphics && metalReady) {
		const auto &base = scene.layers[0];
		if (!base.surface || base.destination[0] || base.destination[1] ||
		    (uint32_t)base.destination[2] != fPanelWidth || (uint32_t)base.destination[3] != fPanelHeight) {
			for (uint32_t y = 0; y < fPanelHeight; y++) bzero(fBase + (size_t)y * fRowBytes, fPanelWidth * 4);
		}
		for (unsigned i = 0; i < SWAP_LAYERS; i++) {
			const auto &l = scene.layers[i];
			if (!l.surface) continue;
			const int32_t *cover = nullptr;
			if (fApkSurface[i]->info.planeCount) {
				for (unsigned j = i + 1; j < SWAP_LAYERS; ++j) {
					if (scene.layers[j].surface && fApkSurface[j]->info.planeCount) {
						cover = scene.layers[j].destination;
						break;
					}
				}
			}
			drawLayer(fApkSurface[i], l.source, fApkDest[i], false, i != 0, cover);
		}
	}
	if (layered && !directScene) {
		scene.band_plane = selectApkBandPlane(scene);
		for (unsigned i = 0; i < SWAP_LAYERS; i++) {
			const auto &l = scene.layers[i];
			if (l.surface && !l.texture) drawLayer(fApkSurface[i], l.source, fApkDest[i], scene.band_plane == i + 1);
		}
	}
	fApkBandsValid = scene.band_plane != 0;
	if (fScanout != NULL) {
		__atomic_store_n(fScanout + 1, ++fPanelSequence, __ATOMIC_RELEASE);
	}
	if (layered && !directScene) publishApkScene(channel, &scene, false);
	drawn = mach_absolute_time();
	if (recorded != NULL) {
		record(recorded);
	}
	fSwapsShown++;
	if (gTouchLat) {
		hakios_tl("tl: v %u ready %llu shown %llu done %llu\n", swapWord(swap, SWAP_ID), micros(ready), micros(shown),
		    micros(drawn));
	}
	if (layers != fLayersShown) {
		IOLog("MiniIOMobileFramebuffer: swap #%u: surfaces in layers 0x%x now (0x%x before): %u %u %u %u\n", fSwapsShown, layers,
		    fLayersShown, swapWord(swap, SWAP_SURFACE(0)), swapWord(swap, SWAP_SURFACE(1)), swapWord(swap, SWAP_SURFACE(2)),
		    swapWord(swap, SWAP_SURFACE(3)));
		fLayersShown = layers;
	}

	/* every five seconds in which something was drawn: how many frames, and what each cost here */
	fStatFrames++;
	fStatDrawing += mach_absolute_time() - began;
	if (fStatSince == 0) {
		fStatSince = began;
	}
	absolutetime_to_nanoseconds(mach_absolute_time() - fStatSince, &nanos);
	if (nanos >= 5 * NSEC_PER_SEC) {
		uint64_t drawing, waiting, beat;
		unsigned different;

		absolutetime_to_nanoseconds(fStatDrawing, &drawing);
		absolutetime_to_nanoseconds(fStatWaiting, &waiting);
		absolutetime_to_nanoseconds(fStatBeatWait, &beat);
		IOLog("MiniIOMobileFramebuffer: %u frames in %llu ms (%llu a second), %llu us each in the driver, after %llu us "
		    "waiting for the GPU and, %u of them, %llu us for the next refresh; %u swaps waited for the frame before, "
		    "%u gave up; %u swaps came a refresh late themselves\n", fStatFrames, nanos / NSEC_PER_MSEC,
		    fStatFrames * NSEC_PER_SEC / nanos, drawing / fStatFrames / NSEC_PER_USEC,
		    waiting / fStatFrames / NSEC_PER_USEC, fStatOnBeat, fStatOnBeat ? beat / fStatOnBeat / NSEC_PER_USEC : 0,
		    fStatHeld, fStatLost, fStatSwapsLate);
		fStatSwapsLate = 0;
		for (different = 0; different < 8 && fStatSurfaces[different] != 0; different++) {
		}
		if (different == 8 && fStatFrames > 8) {
			uint32_t made, freed, again;
			uint64_t making, freeing;

			/* (CoreAnimation has made itself a new surface for every frame: see "the frames' surfaces" above) */
			MiniIOSurfaceCost(&made, &making, &freed, &freeing, &again);
			IOLog("MiniIOMobileFramebuffer: the frames came in surfaces %u, %u, %u, %u, %u and on, none twice; in that time "
			    "%u surfaces of all kinds were made, in %llu us each (%u of them of memory kept from one before), and %u "
			    "freed, in %llu us each\n", fStatSurfaces[0], fStatSurfaces[1], fStatSurfaces[2], fStatSurfaces[3],
			    fStatSurfaces[4], made, making, again, freed, freeing);
		}
		bzero(fStatSurfaces, sizeof(fStatSurfaces));
		fStatHeld = fStatLost = fStatOnBeat = 0;
		fStatWaiting = fStatBeatWait = 0;
		reportFrameTimes();
		if (fDiff) {
			IOLog("MiniIOMobileFramebuffer: %llu pixels of the panel changed a frame, all within %u,%u to %u,%u\n",
			    fDiffPixels / fStatFrames, fDiffLeft, fDiffTop, fDiffRight, fDiffBottom);
			fDiffPixels = 0;
			fDiffLeft = fDiffTop = ~0u;
			fDiffRight = fDiffBottom = 0;
		}
		fStatFrames = 0;
		fStatDrawing = 0;
		fStatSince = 0;
	}
	IOLockUnlock(fLock);
}

/* * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * */

class IOMobileFramebufferUserClient : public IOUserClient
{
	OSDeclareDefaultStructors(IOMobileFramebufferUserClient);

	task_t                  fTask;
	IOMobileFramebuffer *   fOwner;
	SwapReceipt             fReceipts[SWAP_QUEUE + 1];
	IOLock *                fLock;
	mach_port_t             fPorts[kFBNotifyTypes];
	mach_vm_address_t       fCallbacks[kFBNotifyTypes];
	io_user_reference_t     fRefcons[kFBNotifyTypes];
	thread_call_t           fVSyncCall;
	uint64_t                fVSyncCount;
	uint64_t                fVSyncTime;             /* when the refresh being waited for is due */
	uint64_t                fVSyncPeriod;
	uint64_t                fVSyncWindow, fVSyncLate, fVSyncWorst, fVSyncSkipped;
	bool                    fVSyncRunning;
	bool                    fVSyncTrace;
	bool                    fClosed;

	static void vsyncFired(thread_call_param_t self, thread_call_param_t unused);
	void vsync(void);
	void armVSync(void);
	void scheduleVSync(uint64_t deadline, uint64_t period);

public:
	virtual bool initWithTask(task_t owningTask, void * securityID, UInt32 type, OSDictionary * properties) APPLE_KEXT_OVERRIDE;
	virtual bool start(IOService * provider) APPLE_KEXT_OVERRIDE;
	virtual IOReturn message(UInt32 type, IOService *provider, void *argument) APPLE_KEXT_OVERRIDE;
	virtual IOReturn clientClose(void) APPLE_KEXT_OVERRIDE;
	virtual void free(void) APPLE_KEXT_OVERRIDE;
	virtual IOReturn registerNotificationPort(mach_port_t port, UInt32 type, io_user_reference_t refCon) APPLE_KEXT_OVERRIDE;
	virtual IOReturn externalMethod(uint32_t selector, IOExternalMethodArguments * args,
	    IOExternalMethodDispatch * dispatch, OSObject * target, void * reference) APPLE_KEXT_OVERRIDE;
	virtual IOReturn clientMemoryForType(UInt32 type, IOOptionBits * options,
	    IOMemoryDescriptor ** memory) APPLE_KEXT_OVERRIDE;
};

OSDefineMetaClassAndStructors(IOMobileFramebufferUserClient, IOUserClient);

bool
IOMobileFramebufferUserClient::initWithTask(task_t owningTask, void * securityID, UInt32 type, OSDictionary * properties)
{
	if (!IOUserClient::initWithTask(owningTask, securityID, type, properties)) {
		return false;
	}
	fTask = owningTask;
	fLock = IOLockAlloc();
	return fLock != NULL;
}

bool
IOMobileFramebufferUserClient::start(IOService * provider)
{
	fOwner = OSDynamicCast(IOMobileFramebuffer, provider);
	if (fOwner == NULL || !IOUserClient::start(provider)) {
		return false;
	}
	fVSyncPeriod = fOwner->refreshPeriod();
	fVSyncCall = thread_call_allocate_with_options(&IOMobileFramebufferUserClient::vsyncFired, this,
	    THREAD_CALL_PRIORITY_HIGH, THREAD_CALL_OPTIONS_ONCE);
	return fVSyncCall != NULL;
}

IOReturn
IOMobileFramebufferUserClient::message(UInt32 type, IOService *provider, void *argument)
{
	if (type != kIOMessageServicePropertyChange) return IOUserClient::message(type, provider, argument);
	IOLockLock(fLock);
	if (fVSyncRunning && !fClosed && provider == fOwner) {
		uint64_t period = fOwner->refreshPeriod();
		uint64_t now = mach_absolute_time();
		if (period != fVSyncPeriod && fVSyncTime > now && thread_call_cancel(fVSyncCall)) {
			uint64_t next = fVSyncTime - fVSyncPeriod + period;
			scheduleVSync(next > now ? next : now, period);
		}
	}
	IOLockUnlock(fLock);
	return kIOReturnSuccess;
}

IOReturn
IOMobileFramebufferUserClient::clientClose(void)
{
	if (fLock != NULL) {
		IOLockLock(fLock);
		fClosed = true;
		IOLockUnlock(fLock);
	}
	if (fVSyncCall != NULL) {
		thread_call_cancel_wait(fVSyncCall);
	}
	if (!isInactive()) {
		terminate();
	}
	return kIOReturnSuccess;
}

void
IOMobileFramebufferUserClient::free(void)
{
	if (fVSyncCall != NULL) {
		thread_call_cancel_wait(fVSyncCall);
		thread_call_free(fVSyncCall);
		fVSyncCall = NULL;
	}
	for (unsigned i = 0; i < kFBNotifyTypes; i++) {
		if (fPorts[i] != NULL) {
			releaseNotificationPort(fPorts[i]);
			fPorts[i] = NULL;
		}
	}
	if (fLock != NULL) {
		IOLockFree(fLock);
		fLock = NULL;
	}
	IOUserClient::free();
}

IOReturn
IOMobileFramebufferUserClient::registerNotificationPort(mach_port_t port, UInt32 type, io_user_reference_t refCon)
{
	mach_port_t old;

	IOLog("MiniIOMobileFramebuffer: notification port for type %u\n", (unsigned) type);
	if (type >= kFBNotifyTypes) {
		return kIOReturnBadArgument;
	}
	IOLockLock(fLock);
	old = fPorts[type];
	fPorts[type] = port;
	if (type == kFBNotifyVSync && port != NULL && fCallbacks[type] != 0 && !fVSyncRunning && !fClosed) {
		fVSyncRunning = true;
		armVSync();
	}
	IOLockUnlock(fLock);
	if (old != NULL) {
		releaseNotificationPort(old);
	}
	return kIOReturnSuccess;
}

void
IOMobileFramebufferUserClient::vsyncFired(thread_call_param_t self, thread_call_param_t unused)
{
	((IOMobileFramebufferUserClient *) self)->vsync();
}

/* With the lock held. */
void
IOMobileFramebufferUserClient::armVSync(void)
{
	uint64_t period = fOwner->refreshPeriod();
	uint64_t now = mach_absolute_time();
	uint64_t next = (period == fVSyncPeriod ? fVSyncTime : now) + period;

	/* one refresh after the last, not after whenever we got round to this: the rate does not drift */
	if (gApkScanout && next <= now) {
		next += ((now - next) / period + 1) * period;
	} else if (next <= now || next > now + 2 * period) {
		next = now + period;
	}
	scheduleVSync(next, period);
}

void
IOMobileFramebufferUserClient::scheduleVSync(uint64_t deadline, uint64_t period)
{
	fVSyncTime = deadline;
	fVSyncPeriod = period;
	if (gApkScanout) {
		thread_call_enter_delayed_with_leeway(fVSyncCall, NULL, fVSyncTime, 0, THREAD_CALL_DELAY_SYS_CRITICAL);
	} else {
		thread_call_enter_delayed(fVSyncCall, fVSyncTime);
	}
}

/*
 * One refresh: tell the client, which gets three 64-bit numbers as six 32-bit halves --
 * the time of this refresh, the same again (the time it was presented), and a counter.
 */
void
IOMobileFramebufferUserClient::vsync(void)
{
	OSAsyncReference64 ref = {};
	io_user_reference_t args[HAKIOS_VSYNC_TRACE_ARGS];
	uint64_t now;
	uint64_t elapsed = 0, late = 0, worst = 0, skipped = 0;

	IOLockLock(fLock);
	now = fVSyncTime;
	if (fClosed || fCallbacks[kFBNotifyVSync] == 0 || fPorts[kFBNotifyVSync] == NULL) {
		fVSyncRunning = false;
	} else {
		fVSyncCount++;
		uint32_t argCount = 6;
		if (gApkScanout) {
			uint64_t fired = mach_absolute_time();
			uint64_t delayTicks = fired > now ? fired - now : 0;
			uint64_t delay = micros(delayTicks);
			uint64_t missed = delayTicks / fVSyncPeriod;

			if (fVSyncTrace) {
				args[HAKIOS_VSYNC_DEADLINE] = now;
				args[HAKIOS_VSYNC_PERIOD] = fVSyncPeriod;
				args[HAKIOS_VSYNC_FIRED] = fired;
				argCount = HAKIOS_VSYNC_TRACE_ARGS;
			}
			now += missed * fVSyncPeriod;
			fVSyncTime = now;
			fVSyncSkipped += missed;
			if (fVSyncWindow == 0) fVSyncWindow = fired;
			if (delay >= 4000) fVSyncLate++;
			if (delay > fVSyncWorst) fVSyncWorst = delay;
			if (fVSyncCount % 300 == 0) {
				elapsed = micros(fired - fVSyncWindow);
				late = fVSyncLate;
				worst = fVSyncWorst;
				skipped = fVSyncSkipped;
				fVSyncWindow = fired;
				fVSyncLate = fVSyncWorst = fVSyncSkipped = 0;
			}
		}
		setAsyncReference64(ref, fPorts[kFBNotifyVSync], fCallbacks[kFBNotifyVSync], fRefcons[kFBNotifyVSync], fTask);
		args[0] = (uint32_t) now;
		args[1] = now >> 32;
		args[2] = (uint32_t) now;
		args[3] = now >> 32;
		args[4] = (uint32_t) fVSyncCount;
		args[5] = fVSyncCount >> 32;
		armVSync();
		if (fVSyncTrace) args[HAKIOS_VSYNC_SEND] = mach_absolute_time();
		sendAsyncResult64WithOptions(ref, kIOReturnSuccess, args, argCount, kIOUserNotifyOptionCanDrop);
	}
	IOLockUnlock(fLock);
	if (elapsed != 0) {
		IOLog("MiniIOMobileFramebuffer: 300 iOS vsync callbacks in %llu us, %llu delayed over 4 ms, max %llu us, %llu missed intervals\n",
		    elapsed, late, worst, skipped);
	}
}

#define HKGPU_GL_CTRL_PA    0x4e000000ULL

IOReturn
IOMobileFramebufferUserClient::clientMemoryForType(UInt32 type, IOOptionBits * options, IOMemoryDescriptor ** memory)
{
	uint64_t address;
	uint64_t span;

	if (type != 2 || memory == NULL) {
		return kIOReturnUnsupported;
	}
	address = HKGPU_GL_CTRL_PA;
	span = HKGPU_GL_SPAN;
	if (gApkScanout) {
		char caller[32];
		proc_selfname(caller, sizeof(caller));
		if (strcmp(caller, "backboardd") != 0) {
			return kIOReturnUnsupported;
		}
		uint64_t configured_span = 0;
		if (PE_parse_boot_argn("apk_draw_size", &configured_span, sizeof(configured_span))) {
			if (configured_span < HKGPU_GL_SPAN || configured_span > 0x800000 ||
			    (configured_span & 0x3fff) != 0) return kIOReturnUnsupported;
			span = configured_span;
		}
		address = apk_draw_address(span);
		if (address == 0) {
			return kIOReturnUnsupported;
		}
	}
	*memory = IOMemoryDescriptor::withAddressRange(address, span, kIODirectionOutIn, NULL);
	if (*memory == NULL) {
		IOLog("MiniIOMobileFramebuffer: draw ring not mapped\n");
		return kIOReturnNoMemory;
	}
	if (options != NULL) {
		*options = 0;
	}
	IOLog("MiniIOMobileFramebuffer: draw ring mapped for a client\n");
	return kIOReturnSuccess;
}

IOReturn
IOMobileFramebufferUserClient::externalMethod(uint32_t selector, IOExternalMethodArguments * args,
    IOExternalMethodDispatch * dispatch, OSObject * target, void * reference)
{
	const uint64_t * in = args->scalarInput;
	uint64_t * out = args->scalarOutput;
	MiniIOSurface * s;

	if (selector < 128 && gFBCalls[selector] < gFBTrace) {
		char procname[32] = "?";

		gFBCalls[selector]++;
		proc_selfname(procname, sizeof(procname));
		IOLog("MiniIOMobileFramebuffer: %s[%d] selector %u (scalars %u in [0x%llx 0x%llx 0x%llx 0x%llx], %u out; "
		    "structure %u in, %u out)\n", procname, proc_selfpid(), selector, args->scalarInputCount,
		    args->scalarInputCount > 0 ? in[0] : 0, args->scalarInputCount > 1 ? in[1] : 0,
		    args->scalarInputCount > 2 ? in[2] : 0, args->scalarInputCount > 3 ? in[3] : 0, args->scalarOutputCount,
		    args->structureInputSize, args->structureOutputSize);
	}

	switch (selector) {
	case HAKIOS_APKGPU_SURFACE_SELECTOR: {
		if (!fOwner->fDrawCtrl || args->scalarInputCount != 4 || !in[0] || !in[1] ||
		    in[0] > UINT32_MAX || in[1] > UINT32_MAX || !in[2] || in[2] > UINT32_MAX || !in[3]) return kIOReturnBadArgument;
		char caller[32];
		proc_selfname(caller, sizeof(caller));
		if (strcmp(caller, "backboardd") != 0) return kIOReturnNotPrivileged;
		s = MiniIOSurfaceCopy((uint32_t)in[0]);
		if (!s) return kIOReturnBadArgument;
		IOLockLock(fOwner->fSwapLock);
		s->apkContent = {(uint32_t)in[1], (uint32_t)in[2], s->shared()->seed, in[3]};
		IOLockUnlock(fOwner->fSwapLock);
		MiniIOSurfaceDrop(s);
		return kIOReturnSuccess;
	}
	case HAKIOS_APKGPU_VSYNC_TRACE_SELECTOR:
		if (!gApkScanout || !gApkLatency) return kIOReturnUnsupported;
		if (args->scalarInputCount != 1 || in[0] > 1) return kIOReturnBadArgument;
		IOLockLock(fLock);
		fVSyncTrace = in[0] != 0;
		IOLockUnlock(fLock);
		return kIOReturnSuccess;
	case HAKIOS_APKGPU_WAIT_SELECTOR:
		if (args->scalarInputCount != 2 || !fOwner->fDrawCtrl) return kIOReturnBadArgument;
		return hakios_apkgpu_wait(in[0], (uint32_t)in[1]) ? kIOReturnSuccess : kIOReturnUnsupported;
	case HAKIOS_APKGPU_KICK_SELECTOR:
		if (!fOwner->fGpuNotify) return kIOReturnUnsupported;
		fOwner->kickGpu();
		return kIOReturnSuccess;

	case kFBMethodGetDisplaySize:                   /* out: width, height */
		if (args->scalarOutputCount < 2) {
			return kIOReturnBadArgument;
		}
		out[0] = fOwner->fWidth;
		out[1] = fOwner->fHeight;
		args->scalarOutputCount = 2;
		return kIOReturnSuccess;

	case kFBMethodGetID:
		if (args->scalarOutputCount < 1) {
			return kIOReturnBadArgument;
		}
		out[0] = 1;
		args->scalarOutputCount = 1;
		return kIOReturnSuccess;

	case kFBMethodGetDotPitch:                      /* out: pixels per inch */
		if (args->scalarOutputCount < 1) {
			return kIOReturnBadArgument;
		}
		out[0] = kFBDotsPerInch * fOwner->fWidth / kFBDefaultWidth;
		args->scalarOutputCount = 1;
		return kIOReturnSuccess;

	case kFBMethodGetLayerDefaultSurface:           /* in: size wanted (or 0, 0); out: a send right for the surface */
		if (args->scalarOutputCount < 1) {
			return kIOReturnBadArgument;
		}
		s = fOwner->defaultSurface();
		if (s == NULL) {
			return kIOReturnNoMemory;
		}
		out[0] = MiniIOSurfaceMakeSendRight(fTask, s);
		args->scalarOutputCount = 1;
		return out[0] != 0 ? kIOReturnSuccess : kIOReturnNoMemory;

	case kFBMethodSwapBegin:                        /* out: the number of the new swap */
		if (args->scalarOutputCount < 1) {
			return kIOReturnBadArgument;
		}
		out[0] = OSIncrementAtomic(&fOwner->fSwapID) + 1;
		args->scalarOutputCount = 1;
		return kIOReturnSuccess;

	case kFBMethodSwapEnd:
		if (args->structureInput == NULL || args->structureInputSize < SWAP_SIZE) {
			IOLog("MiniIOMobileFramebuffer: swap request of %u bytes, expected %u\n", args->structureInputSize, SWAP_SIZE);
			return kIOReturnBadArgument;
		}
		return fOwner->present((const uint8_t *)args->structureInput, fReceipts);

	case kFBMethodSwapWait:
		if (gTouchLat) {
			hakios_tl("tl: w %llu %#llx %#llx at %llu\n", args->scalarInputCount > 0 ? in[0] : 0,
			    args->scalarInputCount > 1 ? in[1] : 0, args->scalarInputCount > 2 ? in[2] : 0, micros(mach_absolute_time()));
		}
		if (args->scalarInputCount == 1 && in[0] <= UINT32_MAX)
			return fOwner->waitForSwap((uint32_t)in[0], fReceipts);
		return kIOReturnSuccess;
	case kFBMethodSwapSignal:
	case kFBMethodSwapCancel:
	case kFBMethodSwapCancelAll:
	case kFBMethodRequestPowerChange:
	case kFBMethodChangeFrameInfo:
		return kIOReturnSuccess;

	case kFBMethodNotifications:                    /* in: callback (0 = off), its argument, type, 0 */
		if (args->scalarInputCount < 3 || in[2] >= kFBNotifyTypes) {
			return kIOReturnBadArgument;
		}
		IOLockLock(fLock);
		fCallbacks[in[2]] = in[0];
		fRefcons[in[2]] = in[1];
		if (in[2] == kFBNotifyVSync && in[0] != 0 && fPorts[kFBNotifyVSync] != NULL && !fVSyncRunning && !fClosed) {
			fVSyncRunning = true;
			armVSync();
		}
		IOLockUnlock(fLock);
		return kIOReturnSuccess;

	case kFBMethodSupportedFrameInfo:               /* in: type; out: how many, and their tags: none */
		if (args->scalarOutputCount >= 1) {
			out[0] = 0;
			args->scalarOutputCount = 1;
		}
		if (args->structureOutput != NULL) {
			bzero(args->structureOutput, args->structureOutputSize);
		}
		return kIOReturnSuccess;

	case kFBMethodGetBlock:                         /* in: which block; out: its bytes */
		if (args->structureOutput == NULL) {
			return kIOReturnBadArgument;
		}
		bzero(args->structureOutput, args->structureOutputSize);
		if (args->scalarInputCount >= 1 && in[0] == 0x40 && args->structureOutputSize >= 12) {
			/* the current mode: its colour and timing identifiers */
			uint32_t ids[2] = { kFBColorID, kFBTimingID };

			memcpy((uint8_t *) args->structureOutput + 4, ids, sizeof(ids));
		}
		return kIOReturnSuccess;

	case kFBMethodGetCurrentAbsoluteTime:
		if (args->scalarOutputCount < 1) {
			return kIOReturnBadArgument;
		}
		out[0] = mach_absolute_time();
		args->scalarOutputCount = 1;
		return kIOReturnSuccess;

	default:
		break;
	}

	if (selector < 128 && !(gFBLogged[selector / 64] & (1ULL << (selector % 64)))) {
		gFBLogged[selector / 64] |= 1ULL << (selector % 64);
		IOLog("MiniIOMobileFramebuffer: selector %u not implemented (scalars %u in [0x%llx 0x%llx 0x%llx], %u out; "
		    "structure %u in, %u out)\n", selector, args->scalarInputCount, args->scalarInputCount > 0 ? in[0] : 0,
		    args->scalarInputCount > 1 ? in[1] : 0, args->scalarInputCount > 2 ? in[2] : 0, args->scalarOutputCount,
		    args->structureInputSize, args->structureOutputSize);
	}
	/* a request that only sets something is accepted; one that wants an answer gets zeros */
	if (args->scalarOutputCount != 0) {
		bzero(out, args->scalarOutputCount * sizeof(out[0]));
	}
	if (args->structureOutput != NULL && args->structureOutputSize != 0) {
		bzero(args->structureOutput, args->structureOutputSize);
	}
	return kIOReturnSuccess;
}

/* * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * * */

/*
 * IOMobileFramebuffer.framework counts the displays it should wait for by looking for
 * children of /arm-io in the device tree whose device_type is "display-subsystem".
 */
static void
publishDisplayNode(void)
{
	IORegistryEntry * armio = IORegistryEntry::fromPath("/arm-io", gIODTPlane);
	IORegistryEntry * node;
	OSDictionary * props;
	OSData * data;

	if (armio == NULL) {
		IOLog("MiniIOMobileFramebuffer: no /arm-io in the device tree\n");
		return;
	}
	node = OSTypeAlloc(IORegistryEntry);
	props = OSDictionary::withCapacity(4);
	if (node != NULL && props != NULL) {
		data = OSData::withBytes("display-subsystem", sizeof("display-subsystem"));
		props->setObject("device_type", data);
		OSSafeReleaseNULL(data);
		data = OSData::withBytes("redwood,framebuffer", sizeof("redwood,framebuffer"));
		props->setObject("compatible", data);
		OSSafeReleaseNULL(data);
		data = OSData::withBytes("disp0", sizeof("disp0"));
		props->setObject("name", data);
		OSSafeReleaseNULL(data);
		if (node->init(props)) {
			node->setName("disp0");
			node->attachToParent(armio, gIODTPlane);
		}
	}
	OSSafeReleaseNULL(props);
	OSSafeReleaseNULL(node);
	armio->release();
}

#include "MiniReims.h"

static void
publishAccelerator(IOService * provider)
{
	IOAcceleratorES * accelerator = OSTypeAlloc(IOAcceleratorES);

	if (accelerator != NULL && accelerator->init() && accelerator->attach(provider)) {
		accelerator->setName("sgx");
		accelerator->connectReims();
		accelerator->registerService();
	}
	OSSafeReleaseNULL(accelerator);
}

/*
 * A picture from inside the kernel (the GPU driver's first ones): rows of 32-bit pixels, put at
 * the top left corner of the panel as they are and cut to its size.
 */
extern "C" void
MiniIOMobileFramebufferShow(const uint8_t * pixels, uint32_t width, uint32_t height, uint32_t rowBytes)
{
	uint32_t columns = width < vinfo.v_width ? width : (uint32_t) vinfo.v_width;
	uint32_t rows = height < vinfo.v_height ? height : (uint32_t) vinfo.v_height;

	if (vinfo.v_baseaddr == 0 || vinfo.v_depth != 32) {
		return;
	}
	for (uint32_t y = 0; y < rows; y++) {
		memcpy((void *) (vinfo.v_baseaddr + (size_t) y * vinfo.v_rowbytes), pixels + (size_t) y * rowBytes,
		    (size_t) columns * 4);
	}
}

void
MiniIOMobileFramebufferStart(IOService * provider)
{
	IOMobileFramebuffer * fb = OSTypeAlloc(IOMobileFramebuffer);

	if (fb == NULL || !fb->init() || !fb->attach(provider)) {
		OSSafeReleaseNULL(fb);
		return;
	}
	if (fb->start(provider)) {
		publishDisplayNode();
		publishAccelerator(provider);
	} else {
		fb->detach(provider);
	}
	fb->release();
}

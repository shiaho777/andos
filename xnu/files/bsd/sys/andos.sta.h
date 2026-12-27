/*
 * Darwin-on-andos: the station boundary.
 *
 * On one side whatever does the scanning and the joining with a radio: the station logic over
 * ath11k on the phone (wifi/lx in the repository). On the other whoever wants a network: the
 * Apple80211 requests of iOS's Wi-Fi side, answered in bsd/dev/andos.apple80211.c, and the
 * kernel's own join of the network it was given in a file (bsd/dev/andos.wifi.c). Frames do
 * not pass here, and neither does "the link is up": those go through bsd/sys/andos.net.h,
 * which the station side calls itself.
 *
 * Between the two stands bsd/dev/andos.sta.c: one thread, on which every call into the station
 * side is made, one at a time, and what the last scan heard, kept for whoever asks.
 *
 * Nothing but C's own types here: the station side is not compiled as XNU's code.
 */
#ifndef _SYS_ANDOS_STA_H_
#define _SYS_ANDOS_STA_H_

#include <stdbool.h>
#include <stdint.h>

#define ANDOS_STA_ELEMENTS_MOST       1024

/* One access point, as a scan heard it. */
struct andos_sta_bss {
	uint8_t bssid[6];
	uint8_t ssid[32], ssid_length;
	uint16_t frequency;                     /* MHz */
	int16_t rssi;                           /* dBm */
	uint16_t beacon_interval;               /* in units of 1024 microseconds */
	uint16_t capability;                    /* the beacon's capability field */
	uint32_t age_ms;                        /* how long ago it was last heard */
	uint16_t elements_length;               /* the beacon's information elements as received: who asks */
	uint8_t elements[ANDOS_STA_ELEMENTS_MOST];    /* reads the network's protection out of them itself */
};

/* What to scan for. All zero: every channel, the radio's own way. */
struct andos_sta_scan {
	uint8_t ssid[32], ssid_length;          /* ask for this network by name (a hidden one answers only then) */
	uint16_t frequencies[64], frequency_count;      /* only these channels */
	bool passive;                           /* only listen */
	uint16_t dwell_ms;                      /* on each channel; 0: the radio's own */
};

enum { ANDOS_STA_OPEN, ANDOS_STA_WPA2_PSK };

struct andos_sta_join {
	uint8_t ssid[32], ssid_length;
	uint8_t bssid[6];                       /* all zero: the access point of that name heard best */
	int security;
	uint8_t pmk[32];                        /* WPA2 with a passphrase: the key made of the passphrase and the name ... */
	uint8_t passphrase[64], passphrase_length;      /* ... or, if this is not empty, the passphrase itself */
};

enum andos_sta_phase { ANDOS_STA_OFF, ANDOS_STA_IDLE, ANDOS_STA_SCANNING, ANDOS_STA_JOINING, ANDOS_STA_JOINED };

struct andos_sta_state {
	enum andos_sta_phase phase;
	struct andos_sta_bss bss;             /* the network joined or being joined */
	int last_error;                         /* why the last join failed or the network was lost (an errno); 0: it was not */
};

#define ANDOS_STA_CHANNEL_PASSIVE     1u      /* the radio may only listen there */
#define ANDOS_STA_CHANNEL_RADAR       2u      /* ... and has to look out for radar */

struct andos_sta_channel {
	uint16_t frequency;                     /* MHz */
	uint16_t flags;
};

/*
 * What the station side supplies. All but state() are called on one thread, one at a time, and
 * may take as long as the thing takes: scan() returns when the scan is over, join() when frames
 * can pass or it is known why not. Each gives 0 or an errno.
 */
struct andos_sta_ops {
	int (*power)(bool on);                  /* off: leave the network, stop the radio; on: start it */
	int (*scan)(const struct andos_sta_scan *what);
	void (*heard)(void (*each)(const struct andos_sta_bss *bss, void *context), void *context);   /* by the last scan */
	int (*join)(const struct andos_sta_join *what);
	int (*leave)(void);
	void (*state)(struct andos_sta_state *state);         /* on any thread; does not sleep */
	unsigned (*channels)(struct andos_sta_channel *channels, unsigned most);      /* what the radio may tune to */
	uint8_t address[6];
};

/* What happens, said to whoever listens (the Apple80211 side). */
enum andos_sta_event {
	ANDOS_STA_POWER,                      /* status: 1 on, 0 off */
	ANDOS_STA_SCAN_DONE,                  /* status: 0, or the scan's errno */
	ANDOS_STA_JOIN_DONE,                  /* status: 0, or the join's errno */
	ANDOS_STA_LINK,                       /* status: 1 a network is joined, 0 it has been left when asked,
	                                         * an errno: it was lost (the access point showed us the door) */
};

#ifdef KERNEL
/* ---- the station side ---- */
void     andos_sta_attach(const struct andos_sta_ops *ops);         /* NULL: it is going away (waits for a call under way) */
void     andos_sta_lost(int error);                                   /* the network joined is gone by itself */

/* ---- who wants a network: each asks and returns; the outcome is an event. 0, or an errno ---- */
bool     andos_sta_present(void);
int      andos_sta_ask_power(bool on);
int      andos_sta_ask_scan(const struct andos_sta_scan *what);
int      andos_sta_ask_join(const struct andos_sta_join *what);
/* ... and joined again whenever the radio is turned on, until some other network is asked for */
int      andos_sta_ask_join_standing(const struct andos_sta_join *what);
int      andos_sta_ask_leave(void);
bool     andos_sta_busy(void);                                        /* something asked for is not over yet */
bool     andos_sta_powered(void);
/* the `index`th access point the last scan heard: true, or false when there are not that many */
bool     andos_sta_heard(unsigned index, struct andos_sta_bss *bss);
void     andos_sta_state(struct andos_sta_state *state);
unsigned andos_sta_channels(struct andos_sta_channel *channels, unsigned most);
bool     andos_sta_address(uint8_t *address);

/* ---- the listener: bsd/dev/andos.apple80211.c ---- */
void     andos_apple80211_event(enum andos_sta_event event, int status);
void     andos_apple80211_summary(void);                              /* what was asked in this run, to the log */
#endif

#endif

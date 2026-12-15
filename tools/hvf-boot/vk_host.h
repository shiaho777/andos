#ifndef HAKIOS_VK_HOST_H
#define HAKIOS_VK_HOST_H

#include <stdint.h>

/* Mac stand-in for the plan's vkQueueSubmit. There is no AHardwareBuffer here.
 * A 64x64 offscreen image is submitted on FRAME_END. A guest fragment module is
 * used when MoltenVK accepts that pipeline; otherwise a small host pipeline is. */
void vk_host_init(void);
void vk_host_shader(uint32_t id, uint32_t stage, const char *spv_path);
void vk_host_pipeline(uint32_t prog, uint32_t vert, uint32_t frag);
void vk_host_tex(uint32_t id, uint32_t w, uint32_t h, uint32_t y0, const void *bgra, uint32_t rows);
void vk_host_draw(uint32_t pipe, uint32_t tex, const float *mvp, const float *verts, uint32_t nvert,
    int sx, int sy, int sw, int sh, int dw, int dh, int blend, int keep_color);
void vk_host_frame(uint32_t frame_id);
void vk_host_shutdown(const char *ppm_path);

#endif

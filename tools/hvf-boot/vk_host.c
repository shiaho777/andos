#define VK_ENABLE_BETA_EXTENSIONS
#include "vk_host.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#define VK_W 1125u
#define VK_H 2436u
#define VK_MODS 64
#define VK_DRAWS 32
#define VK_VERTS 96
#define VK_TEXS 96

struct vk_mod {
	uint32_t id;
	uint32_t stage;
	VkShaderModule module;
};

static int ready;
static unsigned modules_ok, pipelines_ok, pipelines_fail, submits, draws_done, ndraws;
static unsigned ubo_align = 256;
static char draw_note[80] = "clear";

static VkInstance instance;
static VkPhysicalDevice phys;
static VkDevice device;
static VkQueue queue;
static uint32_t qfam;
static VkCommandPool pool;
static VkCommandBuffer cb;
static VkFence fence;
static VkRenderPass rp;
static VkFramebuffer fb;
static VkImage image;
static VkDeviceMemory image_mem;
static VkImageView view;
static VkBuffer staging;
static VkDeviceMemory staging_mem;
static VkBuffer ubo;
static VkDeviceMemory ubo_mem;
static VkBuffer vbo;
static VkDeviceMemory vbo_mem;
static VkDescriptorSetLayout dsl;
static VkDescriptorPool dpool;
static VkDescriptorSet dsets[VK_DRAWS];
static VkSampler sampler;
static VkImageView white_view;
static VkImage white_image;
static VkDeviceMemory white_mem;
static VkPipelineLayout layout_host;
static VkPipelineLayout layout_guest;
static VkShaderModule compat_vert;
static VkShaderModule host_frag;
static VkPipeline draw_pipe;
static VkPipeline color_pipe;
static VkPipelineLayout draw_layout;
static struct vk_mod mods[VK_MODS];
static int nmods;

struct vk_pipe {
	uint32_t id;
	int blend;
	VkPipeline pipeline;
};
static struct vk_pipe pipes[64];
static int npipes;

struct vk_tex {
	uint32_t id, w, h;
	uint8_t *cpu;
	VkImage image;
	VkDeviceMemory memory;
	VkImageView view;
};
static struct vk_tex texs[VK_TEXS];
static int ntexs;

struct vk_draw {
	VkPipeline pipeline;
	uint32_t tex;
	uint32_t nv;
	int sx, sy, sw, sh;
	float mvp[16];
};
struct icon_keep {
	uint32_t tex;
	VkPipeline pipeline;
	uint32_t nv;
	int sx, sy, sw, sh;
	float score;
	float mvp[16];
	float verts[VK_VERTS * 16];
};
static struct icon_keep kept[64];
static int nkept;
static struct vk_draw best_frame[VK_DRAWS];
static float best_frame_verts[VK_DRAWS][VK_VERTS * 16];
static unsigned best_n;
static uint8_t *best_px;
static unsigned best_draws;
static unsigned skipped_fbo, skipped_snap, blend_off, keep_draws, skipped_big, skipped_widget;

struct widget_hit {
	uint32_t tex, tw, th;
	int sx, sy, sw, sh, blend, n;
	float pw, ph;
	uint8_t cr, cg, cb, ca, tr, tg, tb, ta;
};
static struct widget_hit whits[16];
static int nwhits;
static struct { int x, y, w, h; } holes[4];
static int nholes;

static void
note_hole(int x, int y, int w, int h)
{
	int i;

	if (w < 40 || h < 40) {
		return;
	}
	for (i = 0; i < nholes; i++) {
		int ox = holes[i].x > x ? holes[i].x : x;
		int oy = holes[i].y > y ? holes[i].y : y;
		int ex = (holes[i].x + holes[i].w) < (x + w) ? holes[i].x + holes[i].w : x + w;
		int ey = (holes[i].y + holes[i].h) < (y + h) ? holes[i].y + holes[i].h : y + h;

		if (ex > ox && ey > oy) {
			holes[i].x = holes[i].x < x ? holes[i].x : x;
			holes[i].y = holes[i].y < y ? holes[i].y : y;
			holes[i].w = (holes[i].x + holes[i].w > x + w ? holes[i].x + holes[i].w : x + w) - holes[i].x;
			holes[i].h = (holes[i].y + holes[i].h > y + h ? holes[i].y + holes[i].h : y + h) - holes[i].y;
			return;
		}
	}
	if (nholes < 4) {
		holes[nholes].x = x;
		holes[nholes].y = y;
		holes[nholes].w = w;
		holes[nholes].h = h;
		nholes++;
	}
}
static struct vk_draw fdraws[VK_DRAWS];

static int copy_color(void);

static int
vk_ok(VkResult result, const char *what)
{
	if (result != VK_SUCCESS) {
		fprintf(stderr, "hakios-vk: %s failed (%d)\n", what, (int)result);
		return 0;
	}
	return 1;
}

static uint32_t
mem_type(uint32_t bits, VkMemoryPropertyFlags want)
{
	VkPhysicalDeviceMemoryProperties props;
	uint32_t i;

	vkGetPhysicalDeviceMemoryProperties(phys, &props);
	for (i = 0; i < props.memoryTypeCount; i++) {
		if ((bits & (1u << i)) && (props.memoryTypes[i].propertyFlags & want) == want) {
			return i;
		}
	}
	return 0xffffffffu;
}

static VkShaderModule
load_spv_file(const char *path)
{
	FILE *file;
	long size;
	uint32_t *code;
	VkShaderModule module = VK_NULL_HANDLE;
	VkShaderModuleCreateInfo info = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO };

	file = fopen(path, "rb");
	if (file == NULL) {
		return VK_NULL_HANDLE;
	}
	if (fseek(file, 0, SEEK_END) != 0) {
		fclose(file);
		return VK_NULL_HANDLE;
	}
	size = ftell(file);
	if (size < 20 || (size % 4) != 0) {
		fclose(file);
		return VK_NULL_HANDLE;
	}
	rewind(file);
	code = malloc((size_t)size);
	if (code == NULL || fread(code, 1, (size_t)size, file) != (size_t)size) {
		free(code);
		fclose(file);
		return VK_NULL_HANDLE;
	}
	fclose(file);
	info.codeSize = (size_t)size;
	info.pCode = code;
	if (vkCreateShaderModule(device, &info, NULL, &module) != VK_SUCCESS) {
		module = VK_NULL_HANDLE;
	}
	free(code);
	return module;
}

static int
compile_glsl(const char *src_path, const char *spv_path, const char *stage, const char *text)
{
	FILE *file;
	char cmd[512];
	int rc;

	file = fopen(src_path, "w");
	if (file == NULL) {
		return 0;
	}
	fputs(text, file);
	fclose(file);
	snprintf(cmd, sizeof(cmd),
	    "/opt/homebrew/bin/glslangValidator -V -S %s -o %s %s > /tmp/hakios-hvf-boot/vk-tri.log 2>&1",
	    stage, spv_path, src_path);
	rc = system(cmd);
	return rc == 0;
}

static VkPipeline
make_pipe(VkShaderModule vert, VkShaderModule frag, VkPipelineLayout layout, int wide, int do_blend)
{
	VkPipelineShaderStageCreateInfo stages[2] = {
		{ .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
		  .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vert, .pName = "main" },
		{ .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
		  .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = frag, .pName = "main" },
	};
	VkVertexInputBindingDescription bind = { .binding = 0, .stride = wide ? 64u : 24u, .inputRate = VK_VERTEX_INPUT_RATE_VERTEX };
	VkVertexInputAttributeDescription guest_attrs[5] = {
		{ .location = 0, .binding = 0, .format = VK_FORMAT_R32G32B32A32_SFLOAT, .offset = 0 },
		{ .location = 1, .binding = 0, .format = VK_FORMAT_R32G32B32A32_SFLOAT, .offset = 16 },
		{ .location = 2, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT, .offset = 32 },
		{ .location = 3, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT, .offset = 40 },
		{ .location = 4, .binding = 0, .format = VK_FORMAT_R32G32B32_SFLOAT, .offset = 48 },
	};
	VkVertexInputAttributeDescription attrs[2] = {
		{ .location = 0, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT, .offset = 0 },
		{ .location = 1, .binding = 0, .format = VK_FORMAT_R32G32B32A32_SFLOAT, .offset = 8 },
	};
	VkPipelineVertexInputStateCreateInfo vi = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
		.vertexBindingDescriptionCount = 1, .pVertexBindingDescriptions = &bind,
		.vertexAttributeDescriptionCount = wide ? 5u : 2u,
		.pVertexAttributeDescriptions = wide ? guest_attrs : attrs,
	};
	VkPipelineInputAssemblyStateCreateInfo ia = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
		.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
	};
	/* Negative height puts GL's +Y up, which is what these shaders were written for. */
	VkViewport viewport = { .y = (float)VK_H, .width = (float)VK_W, .height = -(float)VK_H, .maxDepth = 1.f };
	VkRect2D scissor = { .extent = { VK_W, VK_H } };
	VkPipelineViewportStateCreateInfo vp = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
		.viewportCount = 1, .pViewports = &viewport, .scissorCount = 1, .pScissors = &scissor,
	};
	VkPipelineRasterizationStateCreateInfo rs = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
		.polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE,
		.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1.f,
	};
	VkPipelineMultisampleStateCreateInfo ms = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
		.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT,
	};
	VkPipelineColorBlendAttachmentState blend = {
		.blendEnable = do_blend ? VK_TRUE : VK_FALSE,
		.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA,
		.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
		.colorBlendOp = VK_BLEND_OP_ADD,
		.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE,
		.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
		.alphaBlendOp = VK_BLEND_OP_ADD,
		.colorWriteMask = 0xfu,
	};
	VkPipelineColorBlendStateCreateInfo cb = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
		.attachmentCount = 1, .pAttachments = &blend,
	};
	VkDynamicState dyn_states[] = { VK_DYNAMIC_STATE_SCISSOR };
	VkPipelineDynamicStateCreateInfo dyn = {
		.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
		.dynamicStateCount = 1, .pDynamicStates = dyn_states,
	};
	VkGraphicsPipelineCreateInfo info = {
		.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
		.stageCount = 2, .pStages = stages,
		.pVertexInputState = &vi, .pInputAssemblyState = &ia, .pViewportState = &vp,
		.pRasterizationState = &rs, .pMultisampleState = &ms, .pColorBlendState = &cb,
		.pDynamicState = &dyn,
		.layout = layout, .renderPass = rp,
	};
	VkPipeline pipeline = VK_NULL_HANDLE;
	VkResult result;

	result = vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline);
	if (result != VK_SUCCESS) {
		return VK_NULL_HANDLE;
	}
	return pipeline;
}

static VkImageView
view_for(uint32_t id)
{
	int i;

	for (i = 0; i < ntexs; i++) {
		if (texs[i].id == id && texs[i].view != VK_NULL_HANDLE) {
			return texs[i].view;
		}
	}
	return white_view;
}

static int
record(void)
{
	VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
	VkClearValue clear = { .color = { .float32 = { 180.f / 255.f, 180.f / 255.f, 180.f / 255.f, 1.f } } };
	VkRenderPassBeginInfo rpbegin = {
		.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
		.renderPass = rp, .framebuffer = fb,
		.renderArea = { .extent = { VK_W, VK_H } },
		.clearValueCount = 1, .pClearValues = &clear,
	};
	VkDeviceSize origin = 0;
	unsigned i;
	void *map;

	if (vkMapMemory(device, ubo_mem, 0, VK_DRAWS * ubo_align, 0, &map) == VK_SUCCESS) {
		for (i = 0; i < ndraws; i++) {
			uint8_t *slot = (uint8_t *)map + (size_t)i * ubo_align;
			float *f = (float *)slot;

			memset(slot, 0, 1024);
			memcpy(slot, fdraws[i].mvp, 64);
			/* Identity for the texcoord mats the shaders apply to UVs. */
			f[16] = f[17] = 1.f;
			f[20] = f[21] = 1.f;
			f[24] = f[25] = 1.f;
			f[28] = f[29] = 1.f;
			f[32] = f[33] = 1.f;
		}
		vkUnmapMemory(device, ubo_mem);
	}
	for (i = 0; i < ndraws; i++) {
		VkDescriptorBufferInfo buf = { .buffer = ubo, .range = 1024 };

		if (fdraws[i].tex == 0xffffffffu) {
			continue;
		}
		VkDescriptorImageInfo img[3];
		VkWriteDescriptorSet write[2];
		VkImageView view = view_for(fdraws[i].tex);
		int s;

		for (s = 0; s < 3; s++) {
			img[s].sampler = sampler;
			img[s].imageView = s == 0 ? view : white_view;
			img[s].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
		}
		memset(write, 0, sizeof(write));
		write[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
		write[0].dstSet = dsets[i];
		write[0].dstBinding = 0;
		write[0].descriptorCount = 1;
		write[0].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC;
		write[0].pBufferInfo = &buf;
		write[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
		write[1].dstSet = dsets[i];
		write[1].dstBinding = 1;
		write[1].descriptorCount = 3;
		write[1].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
		write[1].pImageInfo = img;
		vkUpdateDescriptorSets(device, 2, write, 0, NULL);
	}
	if (vkBeginCommandBuffer(cb, &begin) != VK_SUCCESS) {
		return 0;
	}
	vkCmdBeginRenderPass(cb, &rpbegin, VK_SUBPASS_CONTENTS_INLINE);
	vkCmdBindVertexBuffers(cb, 0, 1, &vbo, &origin);
	for (i = 0; i < ndraws; i++) {
		uint32_t dyn = i * ubo_align;
		VkDeviceSize off = (VkDeviceSize)i * VK_VERTS * 64u;

		if (fdraws[i].tex == 0xffffffffu) {
			VkClearAttachment att = {
				.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .colorAttachment = 0,
			};
			VkClearRect rc = {
				.rect.extent = { VK_W, VK_H }, .layerCount = 1,
			};

			att.clearValue.color.float32[0] = fdraws[i].mvp[0];
			att.clearValue.color.float32[1] = fdraws[i].mvp[1];
			att.clearValue.color.float32[2] = fdraws[i].mvp[2];
			att.clearValue.color.float32[3] = 1.f;
			if (fdraws[i].sw > 0 && fdraws[i].sh > 0) {
				rc.rect.offset.x = fdraws[i].sx > 0 ? fdraws[i].sx : 0;
				rc.rect.offset.y = fdraws[i].sy > 0 ? fdraws[i].sy : 0;
				rc.rect.extent.width = (uint32_t)fdraws[i].sw;
				rc.rect.extent.height = (uint32_t)fdraws[i].sh;
			}
			vkCmdClearAttachments(cb, 1, &att, 1, &rc);
			draws_done++;
			continue;
		}
		if (fdraws[i].pipeline == VK_NULL_HANDLE || fdraws[i].nv < 3) {
			continue;
		}
		VkRect2D clip = { .extent = { VK_W, VK_H } };

		/* Scissor is in the same pixel space as to_pixel, and that y grows toward
		 * the bottom of the picture, which is also Vulkan's framebuffer y. */
		if (fdraws[i].sw > 0 && fdraws[i].sh > 0 && fdraws[i].sx < (int)VK_W && fdraws[i].sy < (int)VK_H) {
			clip.offset.x = fdraws[i].sx > 0 ? (int32_t)fdraws[i].sx : 0;
			clip.offset.y = fdraws[i].sy > 0 ? (int32_t)fdraws[i].sy : 0;
			clip.extent.width = (uint32_t)fdraws[i].sw;
			clip.extent.height = (uint32_t)fdraws[i].sh;
		}
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, fdraws[i].pipeline);
		vkCmdSetScissor(cb, 0, 1, &clip);
		vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, layout_guest, 0, 1, &dsets[i], 1, &dyn);
		vkCmdBindVertexBuffers(cb, 0, 1, &vbo, &off);
		vkCmdDraw(cb, fdraws[i].nv, 1, 0, 0);
		draws_done++;
	}
	{
		int h;

		for (h = 0; h < nholes; h++) {
			VkClearAttachment att = {
				.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .colorAttachment = 0,
			};
			VkClearRect rc = { .layerCount = 1 };

			att.clearValue.color.float32[3] = 1.f;
			rc.rect.offset.x = holes[h].x > 0 ? (int32_t)holes[h].x : 0;
			rc.rect.offset.y = holes[h].y > 0 ? (int32_t)holes[h].y : 0;
			rc.rect.extent.width = (uint32_t)holes[h].w;
			rc.rect.extent.height = (uint32_t)holes[h].h;
			if (rc.rect.offset.x + rc.rect.extent.width > VK_W) {
				rc.rect.extent.width = VK_W - rc.rect.offset.x;
			}
			if (rc.rect.offset.y + rc.rect.extent.height > VK_H) {
				rc.rect.extent.height = VK_H - rc.rect.offset.y;
			}
			if (rc.rect.extent.width == 0 || rc.rect.extent.height == 0) {
				continue;
			}
			vkCmdClearAttachments(cb, 1, &att, 1, &rc);
		}
	}
	vkCmdEndRenderPass(cb);
	return vkEndCommandBuffer(cb) == VK_SUCCESS;
}

static int
upload_image(VkImage img, uint32_t w, uint32_t h, const void *px)
{
	VkBuffer staging_buf;
	VkDeviceMemory staging_m;
	VkBufferCreateInfo bi = {
		.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
		.size = (VkDeviceSize)w * h * 4u, .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
	};
	VkMemoryRequirements req;
	VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	uint32_t mt;
	void *map;
	VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
	VkImageMemoryBarrier to_dst = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
		.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
		.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
		.image = img, .subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
		.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
	};
	VkImageMemoryBarrier to_read = to_dst;
	VkBufferImageCopy region = {
		.imageSubresource = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .layerCount = 1 },
		.imageExtent = { w, h, 1 },
	};
	VkSubmitInfo submit = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb };

	if (vkCreateBuffer(device, &bi, NULL, &staging_buf) != VK_SUCCESS) {
		return 0;
	}
	vkGetBufferMemoryRequirements(device, staging_buf, &req);
	mt = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mt;
	if (mt == 0xffffffffu || vkAllocateMemory(device, &mai, NULL, &staging_m) != VK_SUCCESS) {
		vkDestroyBuffer(device, staging_buf, NULL);
		return 0;
	}
	vkBindBufferMemory(device, staging_buf, staging_m, 0);
	if (vkMapMemory(device, staging_m, 0, bi.size, 0, &map) != VK_SUCCESS) {
		vkFreeMemory(device, staging_m, NULL);
		vkDestroyBuffer(device, staging_buf, NULL);
		return 0;
	}
	memcpy(map, px, (size_t)w * h * 4u);
	vkUnmapMemory(device, staging_m);
	vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	vkResetFences(device, 1, &fence);
	vkResetCommandBuffer(cb, 0);
	vkBeginCommandBuffer(cb, &begin);
	vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_dst);
	vkCmdCopyBufferToImage(cb, staging_buf, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
	to_read.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
	to_read.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
	to_read.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
	to_read.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
	vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, NULL, 0, NULL, 1, &to_read);
	vkEndCommandBuffer(cb);
	if (vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) {
		vkFreeMemory(device, staging_m, NULL);
		vkDestroyBuffer(device, staging_buf, NULL);
		return 0;
	}
	vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	vkFreeMemory(device, staging_m, NULL);
	vkDestroyBuffer(device, staging_buf, NULL);
	return 1;
}

static int
make_sampled(uint32_t w, uint32_t h, const void *px, VkImage *img, VkDeviceMemory *mem, VkImageView *view)
{
	VkImageCreateInfo ii = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
		.imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_B8G8R8A8_UNORM,
		.extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1,
		.samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
		.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
		.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
	};
	VkMemoryRequirements req;
	VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	uint32_t mt;
	VkImageViewCreateInfo vi = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
		.viewType = VK_IMAGE_VIEW_TYPE_2D, .format = VK_FORMAT_B8G8R8A8_UNORM,
		.subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
	};

	if (vkCreateImage(device, &ii, NULL, img) != VK_SUCCESS) {
		return 0;
	}
	vkGetImageMemoryRequirements(device, *img, &req);
	mt = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mt;
	if (mt == 0xffffffffu || vkAllocateMemory(device, &mai, NULL, mem) != VK_SUCCESS) {
		return 0;
	}
	vkBindImageMemory(device, *img, *mem, 0);
	vi.image = *img;
	if (vkCreateImageView(device, &vi, NULL, view) != VK_SUCCESS) {
		return 0;
	}
	return px == NULL || upload_image(*img, w, h, px);
}

void
vk_host_init(void)
{
	const char *iext[] = {
		VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME,
		VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME,
	};
	const char *dext[] = { VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME };
	VkInstanceCreateInfo ici = {
		.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
		.flags = VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR,
		.enabledExtensionCount = 2, .ppEnabledExtensionNames = iext,
	};
	VkDeviceQueueCreateInfo qci = {
		.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
		.queueCount = 1, .pQueuePriorities = (float[]){ 1.f },
	};
	VkDeviceCreateInfo dci = {
		.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
		.queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
		.enabledExtensionCount = 1, .ppEnabledExtensionNames = dext,
	};
	uint32_t nfam = 0, i, mem;
	VkQueueFamilyProperties *fams;
	VkImageCreateInfo imi = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
		.imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_B8G8R8A8_UNORM,
		.extent = { VK_W, VK_H, 1 }, .mipLevels = 1, .arrayLayers = 1,
		.samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
		.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
		.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
	};
	VkMemoryRequirements req;
	VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	VkAttachmentDescription att = {
		.format = VK_FORMAT_B8G8R8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT,
		.loadOp = VK_ATTACHMENT_LOAD_OP_LOAD, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
		.initialLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
		.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
	};
	VkAttachmentReference ref = { .layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
	VkSubpassDescription sub = {
		.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
		.colorAttachmentCount = 1, .pColorAttachments = &ref,
	};
	VkRenderPassCreateInfo rpi = {
		.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
		.attachmentCount = 1, .pAttachments = &att, .subpassCount = 1, .pSubpasses = &sub,
	};
	VkImageViewCreateInfo ivi = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
		.viewType = VK_IMAGE_VIEW_TYPE_2D, .format = VK_FORMAT_B8G8R8A8_UNORM,
		.subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
	};
	VkFramebufferCreateInfo fbi = {
		.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
		.width = VK_W, .height = VK_H, .layers = 1,
	};
	VkBufferCreateInfo bi = {
		.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
		.size = VK_W * VK_H * 4u, .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
	};
	float verts[18] = {
		-0.8f, 0.6f, 1.f, 0.f, 0.f, 1.f,
		0.8f, 0.6f, 0.f, 1.f, 0.f, 1.f,
		0.0f, -0.8f, 0.f, 0.f, 1.f, 1.f,
	};
	VkDescriptorSetLayoutBinding bindings[4] = {
		{ .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC,
		  .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT },
		{ .binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
		  .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT },
		{ .binding = 2, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
		  .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT },
		{ .binding = 3, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
		  .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT },
	};
	VkDescriptorSetLayoutCreateInfo dli = {
		.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
		.bindingCount = 4, .pBindings = bindings,
	};
	VkPipelineLayoutCreateInfo pli = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO };
	VkDescriptorPoolSize dsizes[2] = {
		{ .type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC, .descriptorCount = VK_DRAWS },
		{ .type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .descriptorCount = VK_DRAWS * 3 },
	};
	VkDescriptorPoolCreateInfo dpi = {
		.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
		.maxSets = VK_DRAWS, .poolSizeCount = 2, .pPoolSizes = dsizes,
	};
	VkDescriptorSetLayout set_layouts[VK_DRAWS];
	VkDescriptorSetAllocateInfo dai = {
		.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
		.descriptorSetCount = VK_DRAWS, .pSetLayouts = set_layouts,
	};
	VkDescriptorBufferInfo dbi;
	VkWriteDescriptorSet write = { .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET };
	VkCommandPoolCreateInfo cpi = {
		.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
		.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
	};
	VkCommandBufferAllocateInfo cai = {
		.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
		.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
	};
	VkFenceCreateInfo fci = {
		.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
		.flags = VK_FENCE_CREATE_SIGNALED_BIT,
	};
	void *map;

	setenv("VK_ICD_FILENAMES", "/opt/homebrew/etc/vulkan/icd.d/MoltenVK_icd.json", 1);
	setenv("VK_DRIVER_FILES", "/opt/homebrew/etc/vulkan/icd.d/MoltenVK_icd.json", 1);
	if (!vk_ok(vkCreateInstance(&ici, NULL, &instance), "vkCreateInstance")) {
		return;
	}
	vkEnumeratePhysicalDevices(instance, &nfam, NULL);
	if (nfam == 0) {
		fprintf(stderr, "hakios-vk: no device\n");
		return;
	}
	nfam = 1;
	vkEnumeratePhysicalDevices(instance, &nfam, &phys);
	vkGetPhysicalDeviceQueueFamilyProperties(phys, &nfam, NULL);
	fams = calloc(nfam, sizeof(*fams));
	vkGetPhysicalDeviceQueueFamilyProperties(phys, &nfam, fams);
	qfam = 0xffffffffu;
	for (i = 0; i < nfam; i++) {
		if (fams[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
			qfam = i;
			break;
		}
	}
	free(fams);
	if (qfam == 0xffffffffu) {
		fprintf(stderr, "hakios-vk: no graphics queue\n");
		return;
	}
	qci.queueFamilyIndex = qfam;
	if (!vk_ok(vkCreateDevice(phys, &dci, NULL, &device), "vkCreateDevice")) {
		return;
	}
	vkGetDeviceQueue(device, qfam, 0, &queue);
	if (!vk_ok(vkCreateImage(device, &imi, NULL, &image), "image")) {
		return;
	}
	vkGetImageMemoryRequirements(device, image, &req);
	mem = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mem;
	if (mem == 0xffffffffu || !vk_ok(vkAllocateMemory(device, &mai, NULL, &image_mem), "image memory")) {
		return;
	}
	vkBindImageMemory(device, image, image_mem, 0);
	if (!vk_ok(vkCreateRenderPass(device, &rpi, NULL, &rp), "render pass")) {
		return;
	}
	ivi.image = image;
	if (!vk_ok(vkCreateImageView(device, &ivi, NULL, &view), "image view")) {
		return;
	}
	fbi.renderPass = rp;
	fbi.attachmentCount = 1;
	fbi.pAttachments = &view;
	if (!vk_ok(vkCreateFramebuffer(device, &fbi, NULL, &fb), "framebuffer")) {
		return;
	}
	if (!vk_ok(vkCreateBuffer(device, &bi, NULL, &staging), "staging")) {
		return;
	}
	vkGetBufferMemoryRequirements(device, staging, &req);
	mem = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mem;
	if (mem == 0xffffffffu || !vk_ok(vkAllocateMemory(device, &mai, NULL, &staging_mem), "staging memory")) {
		return;
	}
	vkBindBufferMemory(device, staging, staging_mem, 0);

	{
		VkPhysicalDeviceProperties gp;

		vkGetPhysicalDeviceProperties(phys, &gp);
		if (gp.limits.minUniformBufferOffsetAlignment > ubo_align) {
			ubo_align = (unsigned)gp.limits.minUniformBufferOffsetAlignment;
		}
		if (ubo_align < 1024) {
			ubo_align = 1024;
		}
	}
	bi.size = (VkDeviceSize)VK_DRAWS * ubo_align;
	bi.usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
	if (!vk_ok(vkCreateBuffer(device, &bi, NULL, &ubo), "ubo")) {
		return;
	}
	vkGetBufferMemoryRequirements(device, ubo, &req);
	mem = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mem;
	if (mem == 0xffffffffu || !vk_ok(vkAllocateMemory(device, &mai, NULL, &ubo_mem), "ubo memory")) {
		return;
	}
	vkBindBufferMemory(device, ubo, ubo_mem, 0);
	bi.size = (VkDeviceSize)VK_DRAWS * VK_VERTS * 64u;
	bi.usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
	if (!vk_ok(vkCreateBuffer(device, &bi, NULL, &vbo), "vbo")) {
		return;
	}
	vkGetBufferMemoryRequirements(device, vbo, &req);
	mem = mem_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
	mai.allocationSize = req.size;
	mai.memoryTypeIndex = mem;
	if (mem == 0xffffffffu || !vk_ok(vkAllocateMemory(device, &mai, NULL, &vbo_mem), "vbo memory")) {
		return;
	}
	vkBindBufferMemory(device, vbo, vbo_mem, 0);
	(void)verts;
	(void)map;
	if (!vk_ok(vkCreateDescriptorSetLayout(device, &dli, NULL, &dsl), "set layout")) {
		return;
	}
	pli.setLayoutCount = 1;
	pli.pSetLayouts = &dsl;
	if (!vk_ok(vkCreatePipelineLayout(device, &pli, NULL, &layout_guest), "guest layout")) {
		return;
	}
	pli.setLayoutCount = 0;
	pli.pSetLayouts = NULL;
	if (!vk_ok(vkCreatePipelineLayout(device, &pli, NULL, &layout_host), "host layout")) {
		return;
	}
	if (!vk_ok(vkCreateDescriptorPool(device, &dpi, NULL, &dpool), "descriptor pool")) {
		return;
	}
	for (i = 0; i < VK_DRAWS; i++) {
		set_layouts[i] = dsl;
	}
	dai.descriptorPool = dpool;
	if (!vk_ok(vkAllocateDescriptorSets(device, &dai, dsets), "descriptor set")) {
		return;
	}
	(void)dbi;
	(void)write;

	if (!compile_glsl("/tmp/hakios-hvf-boot/vk-tri.vert", "/tmp/hakios-hvf-boot/vk-tri.vert.spv", "vert",
	    "#version 450\nlayout(location=0) in vec2 pos;\nlayout(location=1) in vec4 color;\n"
	    "layout(location=0) out vec4 v_color;\nvoid main(){ gl_Position=vec4(pos,0.0,1.0); v_color=color; }\n") ||
	    !compile_glsl("/tmp/hakios-hvf-boot/vk-tri.frag", "/tmp/hakios-hvf-boot/vk-tri.frag.spv", "frag",
	    "#version 450\nlayout(location=0) in vec4 v_color;\nlayout(location=0) out vec4 outc;\n"
	    "void main(){ outc = v_color; }\n")) {
		fprintf(stderr, "hakios-vk: triangle shaders did not compile\n");
		return;
	}
	compat_vert = load_spv_file("/tmp/hakios-hvf-boot/vk-tri.vert.spv");
	host_frag = load_spv_file("/tmp/hakios-hvf-boot/vk-tri.frag.spv");
	if (compat_vert == VK_NULL_HANDLE || host_frag == VK_NULL_HANDLE) {
		fprintf(stderr, "hakios-vk: triangle modules were rejected\n");
		return;
	}
	draw_pipe = make_pipe(compat_vert, host_frag, layout_host, 0, 1);
	/* Same vertex layout as guest draws. Fragment is the vertex color, which
	 * vk_host_draw forces to gray 180 for untextured triangles. */
	color_pipe = make_pipe(compat_vert, host_frag, layout_guest, 1, 1);
	if (color_pipe == VK_NULL_HANDLE) {
		fprintf(stderr, "hakios-vk: gray pipeline was rejected\n");
	}
	draw_layout = layout_host;
	if (draw_pipe == VK_NULL_HANDLE) {
		fprintf(stderr, "hakios-vk: host pipeline was rejected\n");
		return;
	}
	cpi.queueFamilyIndex = qfam;
	if (!vk_ok(vkCreateCommandPool(device, &cpi, NULL, &pool), "command pool")) {
		return;
	}
	cai.commandPool = pool;
	if (!vk_ok(vkAllocateCommandBuffers(device, &cai, &cb), "command buffer")) {
		return;
	}
	if (!vk_ok(vkCreateFence(device, &fci, NULL, &fence), "fence")) {
		return;
	}
	{
		VkSamplerCreateInfo sci = {
			.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
			.magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR,
			.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
			.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
			.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
		};
		uint8_t white[4] = { 255, 255, 255, 255 };

		if (!vk_ok(vkCreateSampler(device, &sci, NULL, &sampler), "sampler")) {
			return;
		}
		if (!make_sampled(1, 1, white, &white_image, &white_mem, &white_view)) {
			fprintf(stderr, "hakios-vk: white texture failed\n");
			return;
		}
	}
	{
		/* Black, matching the CPU scanout page. Later frames load this image. */
		VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
		VkImageMemoryBarrier to_dst = {
			.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
			.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
			.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
			.image = image, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
			.subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
		};
		VkImageMemoryBarrier to_color = to_dst;
		VkClearColorValue gray = { .float32 = { 180.f / 255.f, 180.f / 255.f, 180.f / 255.f, 1.f } };
		VkImageSubresourceRange range = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 };
		VkSubmitInfo submit = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb };

		vkResetFences(device, 1, &fence);
		vkBeginCommandBuffer(cb, &begin);
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_dst);
		vkCmdClearColorImage(cb, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &gray, 1, &range);
		to_color.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
		to_color.newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
		to_color.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
		to_color.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
		    0, 0, NULL, 0, NULL, 1, &to_color);
		vkEndCommandBuffer(cb);
		vkQueueSubmit(queue, 1, &submit, fence);
		vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	}
	ready = 1;
	fprintf(stderr, "hakios-vk: MoltenVK device ready, offscreen %ux%u\n", VK_W, VK_H);
}

void
vk_host_shader(uint32_t id, uint32_t stage, const char *spv_path)
{
	VkShaderModule module;

	if (!ready || nmods >= VK_MODS) {
		return;
	}
	module = load_spv_file(spv_path);
	if (module == VK_NULL_HANDLE) {
		if (modules_ok == 0 && nmods == 0) {
			fprintf(stderr, "hakios-vk: shader module %u rejected\n", id);
		}
		return;
	}
	mods[nmods].id = id;
	mods[nmods].stage = stage;
	mods[nmods].module = module;
	nmods++;
	modules_ok++;
}

static VkShaderModule
find_mod(uint32_t id)
{
	int i;

	for (i = 0; i < nmods; i++) {
		if (mods[i].id == id) {
			return mods[i].module;
		}
	}
	return VK_NULL_HANDLE;
}

void
vk_host_pipeline(uint32_t prog, uint32_t vert, uint32_t frag)
{
	VkShaderModule vs, fs;
	VkPipeline pipe;

	(void)prog;
	if (!ready) {
		return;
	}
	vs = find_mod(vert);
	fs = find_mod(frag);
	if (vs == VK_NULL_HANDLE || fs == VK_NULL_HANDLE || npipes + 2 > 64) {
		pipelines_fail++;
		return;
	}
	pipe = make_pipe(vs, fs, layout_guest, 1, 1);
	if (pipe == VK_NULL_HANDLE) {
		pipelines_fail++;
		if (pipelines_fail == 1) {
			fprintf(stderr, "hakios-vk: pipeline %u (vert %u frag %u) rejected\n", prog, vert, frag);
		}
		return;
	}
	pipes[npipes].id = prog;
	pipes[npipes].blend = 1;
	pipes[npipes].pipeline = pipe;
	npipes++;
	pipe = make_pipe(vs, fs, layout_guest, 1, 0);
	if (pipe != VK_NULL_HANDLE) {
		pipes[npipes].id = prog;
		pipes[npipes].blend = 0;
		pipes[npipes].pipeline = pipe;
		npipes++;
	}
	pipelines_ok++;
	if (pipelines_ok == 1) {
		snprintf(draw_note, sizeof(draw_note), "pipeline %u", prog);
		fprintf(stderr, "hakios-vk: pipeline %u uses vert %u frag %u\n", prog, vert, frag);
	}
}

static VkPipeline
find_pipe(uint32_t id, int blend)
{
	int i;
	VkPipeline any = VK_NULL_HANDLE;

	for (i = 0; i < npipes; i++) {
		if (pipes[i].id != id) {
			continue;
		}
		any = pipes[i].pipeline;
		if (pipes[i].blend == blend) {
			return pipes[i].pipeline;
		}
	}
	return any;
}

void
vk_host_tex(uint32_t id, uint32_t w, uint32_t h, uint32_t y0, const void *bgra, uint32_t rows)
{
	struct vk_tex *t = NULL;
	int i;

	if (!ready || id == 0 || w == 0 || h == 0 || w > 1200 || h > 2500 || bgra == NULL || rows == 0) {
		return;
	}
	if (y0 >= h || rows > h - y0) {
		return;
	}
	for (i = 0; i < ntexs; i++) {
		if (texs[i].id == id) {
			t = &texs[i];
			break;
		}
	}
	if (t == NULL) {
		if (ntexs >= VK_TEXS) {
			return;
		}
		t = &texs[ntexs++];
		t->id = id;
	}
	if (t->cpu == NULL || t->w != w || t->h != h) {
		free(t->cpu);
		t->cpu = calloc((size_t)w * h, 4);
		t->w = w;
		t->h = h;
		if (t->view != VK_NULL_HANDLE) {
			vkDestroyImageView(device, t->view, NULL);
			vkDestroyImage(device, t->image, NULL);
			vkFreeMemory(device, t->memory, NULL);
			t->view = VK_NULL_HANDLE;
		}
	}
	if (t->cpu == NULL) {
		return;
	}
	memcpy(t->cpu + (size_t)y0 * w * 4u, bgra, (size_t)rows * w * 4u);
	if (y0 + rows < h) {
		return;
	}
	if (t->view == VK_NULL_HANDLE) {
		if (!make_sampled(w, h, t->cpu, &t->image, &t->memory, &t->view)) {
			fprintf(stderr, "hakios-vk: texture %u upload failed\n", id);
			t->view = VK_NULL_HANDLE;
		}
		return;
	}
	upload_image(t->image, w, h, t->cpu);
}

void
vk_host_draw(uint32_t pipe, uint32_t tex, const float *mvp, const float *verts, uint32_t nvert,
    int sx, int sy, int sw, int sh, int dest_w, int dest_h, int blend, int keep_color)
{
	VkPipeline pipeline;
	void *map;
	/* Clip space is normalized to the draw framebuffer. Only the phone surface
	 * (1125x2436) lines up with this image. A widget FBO stretched across it
	 * is the white page. */
	int screen = dest_w >= 1000 && dest_h >= 2000;

	if (!ready || nvert < 3 || verts == NULL || ndraws >= VK_DRAWS) {
		return;
	}
	if ((dest_w > 0 || dest_h > 0) && !screen) {
		skipped_fbo++;
		return;
	}
	/* A guest glClear. The color pipeline never landed these pixels. */
	if (keep_color) {
		fdraws[ndraws].pipeline = VK_NULL_HANDLE;
		fdraws[ndraws].tex = 0xffffffffu;
		fdraws[ndraws].nv = 0;
		fdraws[ndraws].sx = sx;
		fdraws[ndraws].sy = sy;
		fdraws[ndraws].sw = sw;
		fdraws[ndraws].sh = sh;
		fdraws[ndraws].mvp[0] = verts != NULL ? verts[4] : 0.f;
		fdraws[ndraws].mvp[1] = verts != NULL ? verts[5] : 0.f;
		fdraws[ndraws].mvp[2] = verts != NULL ? verts[6] : 0.f;
		ndraws++;
		keep_draws++;
		return;
	}
	if (tex == 0) {
		pipeline = color_pipe;
	} else {
		pipeline = find_pipe(pipe, blend);
		if (!blend) {
			blend_off++;
		}
	}
	if (pipeline == VK_NULL_HANDLE) {
		return;
	}
	if (nvert > VK_VERTS) {
		nvert = VK_VERTS;
	}
	{
		float minx = 1.f, maxx = -1.f, miny = 1.f, maxy = -1.f, score = 1.e9f;
		uint32_t i;

		for (i = 0; i < nvert; i++) {
			float x = verts[i * 16], y = verts[i * 16 + 1];

			if (x < minx) minx = x;
			if (x > maxx) maxx = x;
			if (y < miny) miny = y;
			if (y > maxy) maxy = y;
		}
		if (tex == 0 && !keep_color) {
			float top = (1.f - maxy) * 0.5f * 2436.f;
			float bot = (1.f - miny) * 0.5f * 2436.f;

			/* The dock background stays the black clear. A page-sized gray quad
			 * would paint over it. */
			if (bot > 2160.f && top < 2160.f && (sh <= 0 || sh > 1800)) {
				if (sw <= 0 || sh <= 0) {
					sx = 0;
					sy = 0;
					sw = 1125;
					sh = 2160;
				} else if (sy < 2160 && sy + sh > 2160) {
					sh = 2160 - sy;
				}
			}
		}
		if (tex != 0) {
			int big = 0, found = 0, slot = -1;
			float tw = 0.f, th = 0.f, pix_w, pix_h, dw, dh;
			const uint8_t *center = NULL;

			if (view_for(tex) == white_view) {
				return;
			}
			for (i = 0; i < (uint32_t)ntexs; i++) {
				if (texs[i].id == tex) {
					found = 1;
					tw = (float)texs[i].w;
					th = (float)texs[i].h;
					if (texs[i].cpu != NULL && texs[i].w > 0 && texs[i].h > 0) {
						center = texs[i].cpu + (((size_t)texs[i].h / 2) * texs[i].w +
						    texs[i].w / 2) * 4;
					}
					/* A phone-sized texture is a snapshot. Drawn full-screen it copies the
					 * icon grid again. Drawn through a small scissor it is the
					 * widget interior. */
					big = (texs[i].w >= 1000 && texs[i].h >= 1800) ||
					    (!screen && (texs[i].w > 320 || texs[i].h > 320));
					if (big && sw > 0 && sh > 0 && sw <= 1000 && sh <= 900) {
						big = 0;
					}
					break;
				}
			}
			if (!found || big) {
				if (big) {
					skipped_snap++;
				}
				return;
			}
			/* NDC span 2 is the full screen. The home-screen cell is about the texture's own size. */
			pix_w = (maxx - minx) * 0.5f * 1125.f;
			pix_h = (maxy - miny) * 0.5f * 2436.f;
			/* Widget-sized quads whose shader paints vertex white. One is a 2x2
			 * white texel stretched to the cell. The other samples a black
			 * texture on the CPU and still comes out white here. */
			if (pix_w > 300.f && pix_h > 300.f && pix_w < 900.f && pix_h < 900.f &&
			    verts != NULL && verts[4] > 0.9f && verts[5] > 0.9f && verts[6] > 0.9f) {
				if (tw <= 8.f && th <= 8.f) {
					skipped_widget++;
					return;
				}
				/* Guest shader emits the white vertex color. The CPU samples
				 * this black texture. Remember the rect and paint it after the
				 * gray page quads, which are submitted later. */
				if (center != NULL && center[0] < 8 && center[1] < 8 && center[2] < 8) {
					note_hole((int)((minx * 0.5f + 0.5f) * 1125.f),
					    (int)((1.f - maxy) * 0.5f * 2436.f), (int)pix_w, (int)pix_h);
					skipped_widget++;
					return;
				}
			}
			dw = pix_w - tw;
			dh = pix_h - th;
			if (dw < 0.f) {
				dw = -dw;
			}
			if (dh < 0.f) {
				dh = -dh;
			}
			score = dw + dh;
			for (i = 0; i < (uint32_t)nkept; i++) {
				if (kept[i].tex == tex) {
					slot = (int)i;
					break;
				}
			}
			if (slot >= 0 && score >= kept[slot].score) {
				slot = -2;
			}
			if (slot != -2) {
				if (slot < 0) {
					if (nkept >= 64) {
						slot = -2;
					} else {
						slot = nkept++;
					}
				}
				if (slot >= 0) {
					kept[slot].tex = tex;
					kept[slot].pipeline = pipeline;
					kept[slot].nv = nvert;
					kept[slot].sx = sx;
					kept[slot].sy = sy;
					kept[slot].sw = sw;
					kept[slot].sh = sh;
					kept[slot].score = score;
					if (mvp != NULL) {
						memcpy(kept[slot].mvp, mvp, 64);
					} else {
						memset(kept[slot].mvp, 0, 64);
						kept[slot].mvp[0] = kept[slot].mvp[5] = kept[slot].mvp[10] = kept[slot].mvp[15] = 1.f;
					}
					memcpy(kept[slot].verts, verts, (size_t)nvert * 64u);
				}
			}
		}
		{
			float x0 = (minx * 0.5f + 0.5f) * 1125.f;
			float x1 = (maxx * 0.5f + 0.5f) * 1125.f;
			float y0 = (1.f - maxy) * 0.5f * 2436.f;
			float y1 = (1.f - miny) * 0.5f * 2436.f;
			float iw = (x1 < 540.f ? x1 : 540.f) - (x0 > 80.f ? x0 : 80.f);
			float ih = (y1 < 540.f ? y1 : 540.f) - (y0 > 130.f ? y0 : 130.f);

			if (iw > 80.f && ih > 80.f && nwhits < 16 && tex != 0) {
				struct widget_hit *hit = NULL;
				uint32_t tw = 0, th = 0;
				uint8_t tr = 0, tg = 0, tb = 0, ta = 0;
				int k;

				for (k = 0; k < ntexs; k++) {
					if (texs[k].id == tex && texs[k].cpu != NULL) {
						size_t cx = (size_t)texs[k].w / 2, cy = (size_t)texs[k].h / 2;
						const uint8_t *p = texs[k].cpu + (cy * texs[k].w + cx) * 4;

						tw = texs[k].w;
						th = texs[k].h;
						tb = p[0];
						tg = p[1];
						tr = p[2];
						ta = p[3];
						break;
					}
				}
				for (k = 0; k < nwhits; k++) {
					if (whits[k].tex == tex && whits[k].sw == sw && whits[k].sh == sh) {
						hit = &whits[k];
						break;
					}
				}
				if (hit == NULL) {
					hit = &whits[nwhits++];
					hit->tex = tex;
					hit->tw = tw;
					hit->th = th;
					hit->sx = sx;
					hit->sy = sy;
					hit->sw = sw;
					hit->sh = sh;
					hit->blend = blend;
					hit->pw = x1 - x0;
					hit->ph = y1 - y0;
					hit->cr = (uint8_t)(verts[4] * 255.f);
					hit->cg = (uint8_t)(verts[5] * 255.f);
					hit->cb = (uint8_t)(verts[6] * 255.f);
					hit->ca = (uint8_t)(verts[7] * 255.f);
					hit->tr = tr;
					hit->tg = tg;
					hit->tb = tb;
					hit->ta = ta;
				}
				hit->n++;
			}
		}
	}
	if (vkMapMemory(device, vbo_mem, 0, (VkDeviceSize)VK_DRAWS * VK_VERTS * 64u, 0, &map) != VK_SUCCESS) {
		return;
	}
	memcpy((uint8_t *)map + (size_t)ndraws * VK_VERTS * 64u, verts, (size_t)nvert * 64u);
	if (tex == 0 && !keep_color) {
		float *v = (float *)((uint8_t *)map + (size_t)ndraws * VK_VERTS * 64u);
		uint32_t k;

		for (k = 0; k < nvert; k++) {
			v[k * 16u + 4] = 180.f / 255.f;
			v[k * 16u + 5] = 180.f / 255.f;
			v[k * 16u + 6] = 180.f / 255.f;
			v[k * 16u + 7] = 1.f;
		}
	}
	vkUnmapMemory(device, vbo_mem);
	if (keep_color) {
		keep_draws++;
	}
	fdraws[ndraws].pipeline = pipeline;
	fdraws[ndraws].tex = tex;
	fdraws[ndraws].nv = nvert;
	fdraws[ndraws].sx = sx;
	fdraws[ndraws].sy = sy;
	fdraws[ndraws].sw = sw;
	fdraws[ndraws].sh = sh;
	if (mvp != NULL) {
		memcpy(fdraws[ndraws].mvp, mvp, 64);
	} else {
		memset(fdraws[ndraws].mvp, 0, 64);
		fdraws[ndraws].mvp[0] = fdraws[ndraws].mvp[5] = fdraws[ndraws].mvp[10] = fdraws[ndraws].mvp[15] = 1.f;
	}
	ndraws++;
}

void
vk_host_frame(uint32_t frame_id)
{
	VkSubmitInfo submit = {
		.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
		.commandBufferCount = 1, .pCommandBuffers = &cb,
	};

	(void)frame_id;
	if (!ready) {
		return;
	}
	if (vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull) != VK_SUCCESS) {
		return;
	}
	vkResetFences(device, 1, &fence);
	vkResetCommandBuffer(cb, 0);
	if (!record() || vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) {
		fprintf(stderr, "hakios-vk: submit failed\n");
		ready = 0;
		ndraws = 0;
		return;
	}
	submits++;
	if (ndraws > best_n) {
		void *snap;

		if (vkMapMemory(device, vbo_mem, 0, (VkDeviceSize)VK_DRAWS * VK_VERTS * 64u, 0, &snap) == VK_SUCCESS) {
			unsigned i;

			for (i = 0; i < ndraws && i < VK_DRAWS; i++) {
				best_frame[i] = fdraws[i];
				memcpy(best_frame_verts[i], (uint8_t *)snap + (size_t)i * VK_VERTS * 64u,
				    (size_t)fdraws[i].nv * 64u);
			}
			best_n = ndraws;
			vkUnmapMemory(device, vbo_mem);
		}
	}
	ndraws = 0;
}

static void
replay_icons(void)
{
	void *map;
	VkSubmitInfo submit = {
		.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
		.commandBufferCount = 1, .pCommandBuffers = &cb,
	};
	int i;

	if (best_n == 0) {
		return;
	}
	if (vkMapMemory(device, vbo_mem, 0, (VkDeviceSize)VK_DRAWS * VK_VERTS * 64u, 0, &map) != VK_SUCCESS) {
		return;
	}
	ndraws = 0;
	for (i = 0; i < (int)best_n && ndraws < VK_DRAWS; i++) {
		memcpy((uint8_t *)map + (size_t)ndraws * VK_VERTS * 64u, best_frame_verts[i],
		    (size_t)best_frame[i].nv * 64u);
		fdraws[ndraws] = best_frame[i];
		ndraws++;
	}
	vkUnmapMemory(device, vbo_mem);
	vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	vkResetFences(device, 1, &fence);
	vkResetCommandBuffer(cb, 0);
	if (!record() || vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) {
		ndraws = 0;
		return;
	}
	vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	best_draws = best_n;
	ndraws = 0;
}

static int
copy_color(void)
{
	VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
	VkImageMemoryBarrier bar = {
		.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
		.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
		.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
		.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
		.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
		.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
		.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
		.image = image,
		.subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
	};
	VkBufferImageCopy region = {
		.imageSubresource = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .layerCount = 1 },
		.imageExtent = { VK_W, VK_H, 1 },
	};
	VkSubmitInfo submit = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb };

	vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull);
	vkResetFences(device, 1, &fence);
	vkResetCommandBuffer(cb, 0);
	if (vkBeginCommandBuffer(cb, &begin) != VK_SUCCESS) {
		return 0;
	}
	vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
	    0, 0, NULL, 0, NULL, 1, &bar);
	vkCmdCopyImageToBuffer(cb, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, staging, 1, &region);
	if (vkEndCommandBuffer(cb) != VK_SUCCESS || vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) {
		return 0;
	}
	return vkWaitForFences(device, 1, &fence, VK_TRUE, 1000000000ull) == VK_SUCCESS;
}

void
vk_host_shutdown(const char *ppm_path)
{
	void *map;
	FILE *file;
	unsigned colored = 0, i;
	const uint8_t *px;

	if (!ready) {
		fprintf(stderr, "hakios-vk: no device, submits 0\n");
		return;
	}
	if (submits == 0 || !copy_color() ||
	    vkMapMemory(device, staging_mem, 0, VK_W * VK_H * 4u, 0, &map) != VK_SUCCESS) {
		fprintf(stderr, "hakios-vk: submits %u modules %u pipelines %u/%u draws %u, no readback\n",
		    submits, modules_ok, pipelines_ok, pipelines_fail, draws_done);
		return;
	}
	file = fopen(ppm_path, "wb");
	if (file != NULL) {
		fprintf(file, "P6\n%u %u\n255\n", VK_W, VK_H);
	}
	px = map;
	for (i = 0; i < VK_W * VK_H; i++) {
		uint8_t b = px[0], g = px[1], r = px[2];

		/* The clear is gray. Count pixels that are not that gray. */
		if (r > g + 12 || g > r + 12 || r > b + 12 || b > r + 12) {
			colored++;
		}
		if (file != NULL) {
			fputc(r, file);
			fputc(g, file);
			fputc(b, file);
		}
		px += 4;
	}
	if (file != NULL) {
		fclose(file);
	}
	if (best_px == NULL) {
		vkUnmapMemory(device, staging_mem);
	}
	fprintf(stderr, "hakios-vk: submits %u modules %u pipelines %u/%u textures %d draws %u best %u %s readback %u colored fbo-skip %u snap-skip %u blend-off %u clear %u big-skip %u widget-skip %u\n",
	    submits, modules_ok, pipelines_ok, pipelines_fail, ntexs, draws_done, best_draws, draw_note, colored,
	    skipped_fbo, skipped_snap, blend_off, keep_draws, skipped_big, skipped_widget);
	{
		int k;

		for (k = 0; k < nwhits; k++) {
			fprintf(stderr,
			    "hakios-vk: widget tex %u %ux%u span %.0fx%.0f scissor %d,%d %dx%d blend %d vcol %u,%u,%u,%u texel %u,%u,%u,%u n %d\n",
			    whits[k].tex, whits[k].tw, whits[k].th, whits[k].pw, whits[k].ph,
			    whits[k].sx, whits[k].sy, whits[k].sw, whits[k].sh, whits[k].blend,
			    whits[k].cr, whits[k].cg, whits[k].cb, whits[k].ca,
			    whits[k].tr, whits[k].tg, whits[k].tb, whits[k].ta, whits[k].n);
		}
	}
}

#ifdef VKHOST_MAIN
int
main(void)
{
	vk_host_init();
	vk_host_frame(1);
	vk_host_shutdown("/tmp/hakios-hvf-boot/vulkan-tri.ppm");
	return 0;
}
#endif

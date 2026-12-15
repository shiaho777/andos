#pragma once

static uint32_t hkExportEvent(void *context, RgfxObjId event)
{
    auto *link = static_cast<RgfxEventShareLink *>(context);
    uint64_t queue = [link->device rgfxListenQueue];
    if (!queue) return MACH_PORT_NULL;
    uint64_t inputs[] = {link->context, event, queue};
    uint64_t outputs[2] = {};
    uint32_t count = 2;
    if (IOConnectCallScalarMethod(rgfxKextConn(link->kext), kRgfxSharedEventMethodExport,
                                  inputs, 3, outputs, &count) || count != 2 || outputs[0] != RGFX_STATUS_OK ||
        outputs[1] >= UINT32_MAX) return MACH_PORT_NULL;
    return static_cast<uint32_t>(outputs[1]);
}

static bool hkImportEvent(void *context, uint32_t port, RgfxObjId event, uint64_t *value)
{
    auto *link = static_cast<RgfxEventShareLink *>(context);
    uint64_t queue = [link->device rgfxListenQueue];
    if (!queue) return false;
    uint64_t inputs[] = {link->context, event, queue, port};
    uint64_t outputs[2] = {};
    uint32_t count = 2;
    if (IOConnectCallScalarMethod(rgfxKextConn(link->kext), kRgfxSharedEventMethodImport,
                                  inputs, 4, outputs, &count) || count != 2 || outputs[0] != RGFX_STATUS_OK)
        return false;
    *value = outputs[1];
    return true;
}

/* nv_platform_metal.m — kernels on the graphics processor of a Mac, through Metal.
 *
 * Part of the platform layer: with nv_platform_posix.c and nv_platform_win32.c, the only runtime
 * files that include a system header. It is compiled on macOS alone, and linked, with the Metal
 * framework, only into a program that has a `gpu` expression.
 *
 * A kernel arrives as Metal Shading Language source and is compiled when it first runs: the
 * compiler that works ahead of time comes with Xcode, and Metal itself is part of the system.
 * A Buffer's pages are handed to Metal as they are, so nothing is copied in either direction.
 */
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include "nv_runtime.h"

static id<MTLDevice> g_device;
static id<MTLCommandQueue> g_queue;
static NSLock *g_lock;

static bool ready(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        g_lock = [NSLock new];
        g_device = MTLCreateSystemDefaultDevice();
        if (g_device) g_queue = [g_device newCommandQueue];
    });
    return g_queue != nil;
}

static _Noreturn void broken(NvKernel *k, const char *what, NSError *e) {
    char m[4096];
    snprintf(m, sizeof m, "the gpu expression at %s %s; NV_GPU=off runs it on the CPU. Metal says: %s", k->where, what,
             e ? e.localizedDescription.UTF8String : "nothing more");
    nv_panic_c(m);
}

static char g_refused;      /* what `state` points at for a kernel that Metal would not take */

/* The compiled kernel, made on first use and kept in the descriptor; nil when Metal would not compile
 * it. That is a fault in nv or in Metal and not in the program, which then runs the twin: it is
 * said once, on the standard error stream. */
static id<MTLComputePipelineState> pipeline(NvKernel *k) {
    [g_lock lock];
    if (!k->state) {
        NSError *e = nil;
        MTLCompileOptions *o = [MTLCompileOptions new];
        /* The arithmetic the program wrote, not a faster approximation of it: an infinity or a NaN means what it does on the CPU. */
        if (@available(macOS 15.0, *)) o.mathMode = MTLMathModeSafe;
        else {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
            o.fastMathEnabled = NO;
#pragma clang diagnostic pop
        }
        id<MTLComputePipelineState> p = nil;
        id<MTLLibrary> lib = [g_device newLibraryWithSource:[NSString stringWithUTF8String:k->source] options:o error:&e];
        if (lib) p = [g_device newComputePipelineStateWithFunction:[lib newFunctionWithName:@"nv_kernel"] error:&e];
        if (p) k->state = (__bridge_retained void *)p;
        else {
            k->state = &g_refused;
            fprintf(stderr, "nv: the gpu expression at %s runs on the CPU: Metal would not compile it (%s)\n", k->where,
                    e ? e.localizedDescription.UTF8String : "no reason given");
        }
    }
    id<MTLComputePipelineState> p = k->state == &g_refused ? nil : (__bridge id<MTLComputePipelineState>)k->state;
    [g_lock unlock];
    return p;
}

static void drop(void *gpu) { CFRelease(gpu); }

/* The Metal buffer over the pages of `b`, made once. */
static id<MTLBuffer> shared(NvBuffer *b) {
    [g_lock lock];
    if (!b->gpu) {
        id<MTLBuffer> m = [g_device newBufferWithBytesNoCopy:b->data length:(NSUInteger)b->bytes options:MTLResourceStorageModeShared deallocator:nil];
        if (m) { b->gpu = (__bridge_retained void *)m; b->drop = drop; }
    }
    id<MTLBuffer> m = b->gpu ? (__bridge id<MTLBuffer>)b->gpu : nil;
    [g_lock unlock];
    return m;
}

int nv_metal_run(NvKernel *k, int64_t i0, int64_t j0, int64_t ni, int64_t nj, NvBuffer *out, int64_t gw, int64_t gh, const nv_word *args, int32_t *err) {
    if (!ready()) return 0;
    @autoreleasepool {
        id<MTLComputePipelineState> p = pipeline(k);
        if (!p) return 0;
        id<MTLBuffer> result = shared(out);
        id<MTLBuffer> flag = [g_device newBufferWithLength:16 options:MTLResourceStorageModeShared];
        if (!result || !flag) return 0;
        memset(flag.contents, 0, 16);

        /* The values the kernel takes, a word each: the ranges first, then what the expression names. */
        size_t n = strlen(k->args);
        int64_t *u = calloc(4 + n, 8);
        u[0] = i0; u[1] = j0; u[2] = ni; u[3] = nj;
        id<MTLCommandBuffer> cb = [g_queue commandBuffer];
        id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
        [enc setComputePipelineState:p];
        [enc setBuffer:result offset:0 atIndex:0];
        [enc setBuffer:flag offset:0 atIndex:1];
        NSUInteger slot = 3;
        for (size_t a = 0; a < n; a++) switch (k->args[a]) {
            case 'f': { float f = (float)nv_to_f(args[a]); memcpy(&u[4 + a], &f, 4); break; }
            case 'B': {
                NvBuffer *b = NV_P(args[a]);
                id<MTLBuffer> m = shared(b);
                if (!m) { free(u); [enc endEncoding]; return 0; }
                [enc setBuffer:m offset:0 atIndex:slot++];
                u[4 + a] = b->len;
                break;
            }
            default: u[4 + a] = args[a]; break;
        }
        [enc setBytes:u length:(4 + n) * 8 atIndex:2];
        free(u);
        NSUInteger w = p.threadExecutionWidth, h = gh > 1 ? p.maxTotalThreadsPerThreadgroup / w : 1;
        [enc dispatchThreads:MTLSizeMake((NSUInteger)gw, (NSUInteger)gh, 1) threadsPerThreadgroup:MTLSizeMake(w, h ? h : 1, 1)];
        [enc endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        if (cb.status != MTLCommandBufferStatusCompleted) broken(k, "did not finish", cb.error);
        *err = *(int32_t *)flag.contents;
    }
    return 1;
}

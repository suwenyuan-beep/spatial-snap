#ifndef BG_INPAINT_H
#define BG_INPAINT_H

#include "composer.h"

#ifdef __cplusplus
extern "C" {
#endif

#define BG_INPAINT_SIZE 512

/**
 * Detects depth-discontinuity disocclusion bands around foreground objects,
 * synthesizes occluded background RGB (with an optional MI-GAN NPU override
 * from <work_dir>/inpaint_bg_rgb.raw) and smooth background depth, unprojects
 * the masked pixels into metric 3D Gaussians, and appends them to `g`.
 *
 * Returns 0 on success (including when 0 disocclusion pixels are found),
 * non-zero on error.
 */
int bg_inpaint_append_gaussians(
    Gaussians3DFlat *g,
    const float *image_nchw,
    const float *depth_layer0,
    int img_size,
    float fpx,
    int orig_w,
    int orig_h,
    const char *work_dir);

#ifdef __cplusplus
}
#endif

#endif /* BG_INPAINT_H */

// A narrow C interface over astcenc, so Rust never repeats its structures.
// Every worker has its own context and hands in whole block rows, which are
// independent of each other. The large block tables are shared with a parent.
#include "astcenc_internal_entry.h"

namespace {
// Pixels are 0xAARRGGBB words, so their bytes are B, G, R, A.
const astcenc_swizzle COLOUR { ASTCENC_SWZ_B, ASTCENC_SWZ_G, ASTCENC_SWZ_R, ASTCENC_SWZ_A };
const astcenc_swizzle OPAQUE { ASTCENC_SWZ_B, ASTCENC_SWZ_G, ASTCENC_SWZ_R, ASTCENC_SWZ_1 };
const astcenc_swizzle COVERAGE { ASTCENC_SWZ_A, ASTCENC_SWZ_A, ASTCENC_SWZ_A, ASTCENC_SWZ_1 };

astcenc_image image(void** slice, unsigned int width, unsigned int height) {
	astcenc_image result {};
	result.dim_x = width;
	result.dim_y = height;
	result.dim_z = 1;
	result.data_type = ASTCENC_TYPE_U8;
	result.data = slice;
	return result;
}
}

extern "C" {

void* amr_astc_open(unsigned int block, float quality, int decode, const void* parent) {
	astcenc_context* context = nullptr;
	if (parent) {
		auto* first = static_cast<const astcenc_context*>(parent);
		if (astcenc_context_alloc(nullptr, 1, &context, first) != ASTCENC_SUCCESS) return nullptr;
		// The quality limit was converted from decibels in the first context
		// already. Converting the copy again would switch the early exit off.
		context->context.config = first->context.config;
		return context;
	}
	astcenc_config config {};
	unsigned int flags = decode ? ASTCENC_FLG_DECOMPRESS_ONLY : ASTCENC_FLG_SELF_DECOMPRESS_ONLY;
	if (astcenc_config_init(ASTCENC_PRF_LDR, block, block, 1, quality, flags, &config) != ASTCENC_SUCCESS) return nullptr;
	if (astcenc_context_alloc(&config, 1, &context, nullptr) != ASTCENC_SUCCESS) return nullptr;
	return context;
}

void amr_astc_close(void* context) {
	astcenc_context_free(static_cast<astcenc_context*>(context));
}

// kind: 0 colour with alpha, 1 opaque colour, 2 the coverage as a grey picture
int amr_astc_encode(void* context, void* pixels, unsigned int width, unsigned int height, int kind, unsigned char* out, size_t size) {
	astcenc_image source = image(&pixels, width, height);
	const astcenc_swizzle& swizzle = kind == 0 ? COLOUR : kind == 1 ? OPAQUE : COVERAGE;
	auto* self = static_cast<astcenc_context*>(context);
	return astcenc_compress_image(self, &source, &swizzle, out, size, 0) == ASTCENC_SUCCESS &&
		astcenc_compress_reset(self) == ASTCENC_SUCCESS;
}

int amr_astc_decode(void* context, const unsigned char* data, size_t size, void* pixels, unsigned int width, unsigned int height) {
	astcenc_image target = image(&pixels, width, height);
	auto* self = static_cast<astcenc_context*>(context);
	return astcenc_decompress_image(self, data, size, &target, &COLOUR, 0) == ASTCENC_SUCCESS &&
		astcenc_decompress_reset(self) == ASTCENC_SUCCESS;
}

}

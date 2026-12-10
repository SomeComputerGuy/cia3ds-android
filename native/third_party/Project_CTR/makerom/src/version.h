#pragma once
#define APP_NAME	"CTR MAKEROM"
#define BIN_NAME	"makerom"
/* Named MAKEROM_VER_* rather than VER_MAJOR/VER_MINOR/VER_PATCH: those
 * names are already the title_ver_index enum in user_settings.h, and as
 * macros they made user_settings.c write titleVersion[19] (makerom's own
 * minor version) instead of titleVersion[VER_MINOR], silently dropping
 * the minor part of -ver/-minor. */
#define MAKEROM_VER_MAJOR	0
#define MAKEROM_VER_MINOR	19
#define MAKEROM_VER_PATCH	0
#define AUTHORS		"3DSGuy"

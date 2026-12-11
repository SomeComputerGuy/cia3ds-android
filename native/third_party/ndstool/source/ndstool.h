#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/param.h>
#include "little.h"
#include "header.h"

#define ROMTYPE_HOMEBREW	0
#define ROMTYPE_MULTIBOOT	1
#define ROMTYPE_NDSDUMPED	2	// decrypted secure area
#define ROMTYPE_ENCRSECURE	3
#define ROMTYPE_MASKROM		4	// unknown layout

/* cia3ds patch: upstream's CLI/banner/overlay declarations here
 * (MAX_FILEMASKS, the BANNER_BINARY/BANNER_IMAGE enum and the
 * header/fNDS globals) are dropped: none of them is used by the
 * vendored encryption/crc code, and DecryptSecureArea keeps its
 * file and header in locals instead (see encryption.cpp). The
 * <sys/stat.h>/<dirent.h>/<fcntl.h>/<vector>/<utility> includes
 * that only served those declarations go with them. */

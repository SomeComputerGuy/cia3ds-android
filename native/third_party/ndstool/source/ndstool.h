#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/param.h>
#include <sys/stat.h>
#include <dirent.h>
#include <fcntl.h>
#include <vector>
#include <utility>
#include "little.h"
#include "header.h"

#define ROMTYPE_HOMEBREW	0
#define ROMTYPE_MULTIBOOT	1
#define ROMTYPE_NDSDUMPED	2	// decrypted secure area
#define ROMTYPE_ENCRSECURE	3
#define ROMTYPE_MASKROM		4	// unknown layout

#define MAX_FILEMASKS		16

enum { BANNER_BINARY, BANNER_IMAGE };

/* cia3ds patch: upstream declares the CLI/banner/overlay globals here
 * (free_file_id, filemasks, arm9filename, ...); none of them is defined
 * or used by the vendored encryption/crc code, so only the two globals
 * our glue defines and shares are declared. */
extern Header header;
extern FILE *fNDS;

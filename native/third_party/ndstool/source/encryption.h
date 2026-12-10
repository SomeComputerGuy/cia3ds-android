#ifndef __ENCRYPTION_H
#define __ENCRYPTION_H

#include "types.h"

/* cia3ds patch: return 0 on success, 1 on verification failure, -1 on IO error,
 * instead of exit()ing; see README.md in this directory. The filename is
 * const: DecryptSecureArea opens it "r+b" but never modifies the string. */
extern int DecryptSecureArea(const char *ndsfilename);
extern int decrypt_arm9(u32 cardheader_gamecode, unsigned char *data);

#endif	// __ENCRYPTION_H

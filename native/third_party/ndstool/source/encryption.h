#ifndef __ENCRYPTION_H
#define __ENCRYPTION_H

#include "types.h"

/* cia3ds patch: return 0 on success, 1 on verification failure, -1 on IO error,
 * instead of exit()ing; see README.md in this directory. The filename is
 * const: DecryptSecureArea opens it "r+b" but never modifies the string.
 * decrypt_arm9 stays TU-local in encryption.cpp, like the Blowfish
 * helpers it drives, so it is not declared here. */
extern int DecryptSecureArea(const char *ndsfilename);

#endif	// __ENCRYPTION_H

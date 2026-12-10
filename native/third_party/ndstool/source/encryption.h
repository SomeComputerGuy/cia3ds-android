#ifndef __ENCRYPTION_H
#define __ENCRYPTION_H

#include "types.h"

/* cia3ds patch: return 0 on success, 1 on verification failure, -1 on IO error,
 * instead of exit()ing; see README.md in this directory. */
extern int EnDecryptSecureArea(char *ndsfilename, char endecrypt_option);
extern int encrypt_arm9(u32 cardheader_gamecode, unsigned char *data);
extern int decrypt_arm9(u32 cardheader_gamecode, unsigned char *data);

#endif	// __ENCRYPTION_H

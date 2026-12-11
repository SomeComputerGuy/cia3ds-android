/*
	Cyclic Redundancy Code (CRC) functions
	by Rafael Vuijk (aka DarkFader)
*/

#ifndef __CRC_H
#define __CRC_H

/*
 * Data
 */
extern unsigned short crc16tab[];

/*
 * CalcCrc16
 * Does not perform final inversion.
 * (cia3ds patch: upstream's generic CalcCcitt/CalcCrc/FCalcCrc/RevCrc/
 * FixCrc/FFixCrc templates and their CCITT-16/CRC-32 instantiations are
 * dropped -- nothing here uses them; CalcCrc16 is the one CRC-16 from
 * upstream's CalcCrc template, as a plain function over const data --
 * the function never writes through it, so the pointer is const.)
 */
inline unsigned short CalcCrc16(const unsigned char *data, unsigned int length)
{
	unsigned short crc = (unsigned short)~0;
	for (unsigned int i=0; i<length; i++)
	{
		crc = (crc >> 8) ^ crc16tab[(crc ^ data[i]) & 0xFF];
	}
	return crc;
}

#endif	// __CRC_H

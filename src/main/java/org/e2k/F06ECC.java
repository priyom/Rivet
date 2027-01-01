// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.

// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.

// Copyright (C) 2026 KidDev
// This program comes with ABSOLUTELY NO WARRANTY

package org.e2k;

// Error correction for F06 and F06a (FSK200/1000) blocks.
//
// After the sync sequence and the block index there are 60 nibbles: 36 of data (the last 4 are the CRC) and 24 of ECC.
// They are 4 interleaved Reed-Solomon codewords, so every 4th nibble belongs to the same codeword.
// Each codeword has 9 data and 6 ECC nibbles, and up to 3 wrong nibbles can be repaired in each of them.
//
// The calculations are done in GF(16) with the polynomial x^4 + x + 1. Nibbles are sent as exponents:
// 0 stands for 0 and any other value n stands for a^(n-1). The generator polynomial has the roots a^1 to a^6.
public class F06ECC {
	private static final int POLYNOMIAL = 0x13;
	private static final int FIELD_ORDER = 15;
	private static final int CODEWORDS = 4;
	private static final int CODEWORD_LENGTH = 15;
	private static final int ECC_LENGTH = 6;
	private static final int MAX_ERRORS = 3;
	private static final int PAYLOAD_START = 6;

	// The 5 check bits of the block index are the XOR of one of these values for every index bit that is set, starting with bit 1.
	// The values for the bits 512 and 1024 are not known.
	private static final int[] INDEX_CHECK_VALUES = {19, 21, 25, 22, 30, 24, 17, 18, 20};

	private int[] exp = new int[FIELD_ORDER];
	private int[] log = new int[FIELD_ORDER + 1];

	public F06ECC() {
		int value = 1;
		for (int i = 0; i < FIELD_ORDER; ++i) {
			exp[i] = value;
			log[value] = i;
			value <<= 1;
			if (value > FIELD_ORDER) {
				value ^= POLYNOMIAL;
			}
		}
	}

	// Returns a repaired copy of a 36-byte block, or null if it can't be repaired.
	// Always check the CRC afterwards. A block with too many errors may be repaired to the wrong data.
	public int[] repair(int[] frame) {
		int[] repairedFrame = frame.clone();
		for (int i = 0; i < CODEWORDS; ++i) {
			int[] codeword = readCodeword(frame, i);
			if (!repairCodeword(codeword)) {
				return null;
			}
			writeCodeword(repairedFrame, i, codeword);
		}
		return repairedFrame;
	}

	// Returns the block index. If its check bits show that a single bit is wrong, that bit is repaired.
	// With more wrong bits the result can still be wrong. That's why a data block is never turned into an info block (#0, #16, ...),
	// because this would hide its data.
	public int getIndex(int[] frame) {
		int index = readIndex(frame);
		if (index >> INDEX_CHECK_VALUES.length != 0) {
			return index;
		}
		int difference = getIndexCheck(index) ^ (frame[5] & 0x1f);
		for (int i = 0; i < INDEX_CHECK_VALUES.length; ++i) {
			if (difference == INDEX_CHECK_VALUES[i]) {
				int repairedIndex = index ^ (1 << i);
				return (repairedIndex % 16 == 0 && index % 16 != 0) ? index : repairedIndex;
			}
		}
		return index;
	}

	// Returns true if the block index was received with the correct check bits.
	public boolean isIndexValid(int[] frame) {
		int index = readIndex(frame);
		return index >> INDEX_CHECK_VALUES.length == 0 && getIndexCheck(index) == (frame[5] & 0x1f);
	}

	// The block index is sent as 11 bits, followed by the 5 check bits.
	private int readIndex(int[] frame) {
		return (frame[4] << 3) | (frame[5] >> 5);
	}

	private int getIndexCheck(int index) {
		int check = 0;
		for (int i = 0; i < INDEX_CHECK_VALUES.length; ++i) {
			if ((index & (1 << i)) != 0) {
				check ^= INDEX_CHECK_VALUES[i];
			}
		}
		return check;
	}

	private int[] readCodeword(int[] frame, int number) {
		int[] codeword = new int[CODEWORD_LENGTH];
		for (int i = 0; i < CODEWORD_LENGTH; ++i) {
			int currByte = frame[PAYLOAD_START + (number + i * CODEWORDS) / 2];
			int nibble = (number % 2 == 0) ? (currByte >> 4) & 0x0f : currByte & 0x0f;
			codeword[i] = (nibble == 0) ? 0 : exp[nibble - 1];
		}
		return codeword;
	}

	private void writeCodeword(int[] frame, int number, int[] codeword) {
		for (int i = 0; i < CODEWORD_LENGTH; ++i) {
			int pos = PAYLOAD_START + (number + i * CODEWORDS) / 2;
			int nibble = (codeword[i] == 0) ? 0 : log[codeword[i]] + 1;
			if (number % 2 == 0) {
				frame[pos] = (nibble << 4) | (frame[pos] & 0x0f);
			} else {
				frame[pos] = (frame[pos] & 0xf0) | nibble;
			}
		}
	}

	// Repairs a codeword, returns false if this is not possible.
	private boolean repairCodeword(int[] codeword) {
		int[] syndromes = getSyndromes(codeword);
		if (isAllZero(syndromes)) {
			return true;
		}

		// Assume 3 errors first. If there are fewer the equations have no single solution, so try again with one less.
		int[] locator = null;
		for (int errors = MAX_ERRORS; errors > 0 && locator == null; --errors) {
			locator = getErrorLocator(syndromes, errors);
		}
		if (locator == null) {
			return false;
		}

		int[] positions = getErrorPositions(locator);
		if (positions == null) {
			return false;
		}
		int[] values = getErrorValues(syndromes, positions);
		for (int i = 0; i < positions.length; ++i) {
			codeword[positions[i]] ^= values[i];
		}
		return isAllZero(getSyndromes(codeword));
	}

	// The syndromes are the codeword evaluated at the roots a^1 to a^6. They are all 0 if there are no errors.
	private int[] getSyndromes(int[] codeword) {
		int[] syndromes = new int[ECC_LENGTH];
		for (int i = 0; i < ECC_LENGTH; ++i) {
			for (int j = 0; j < CODEWORD_LENGTH; ++j) {
				syndromes[i] = multiply(syndromes[i], exp[i + 1]) ^ codeword[j];
			}
		}
		return syndromes;
	}

	// Returns the coefficients of the error locator polynomial, without the constant 1.
	private int[] getErrorLocator(int[] syndromes, int errors) {
		int[][] equations = new int[errors][errors + 1];
		for (int i = 0; i < errors; ++i) {
			for (int j = 0; j < errors; ++j) {
				equations[i][j] = syndromes[errors + i - j - 1];
			}
			equations[i][errors] = syndromes[errors + i];
		}
		return solve(equations);
	}

	// The error positions are where the error locator polynomial is 0. Returns null if some of them are missing.
	private int[] getErrorPositions(int[] locator) {
		int[] positions = new int[locator.length];
		int found = 0;
		for (int pos = 0; pos < CODEWORD_LENGTH; ++pos) {
			int sum = 1;
			for (int i = 0; i < locator.length; ++i) {
				sum ^= multiply(locator[i], getLocation(pos, -(i + 1)));
			}
			if (sum == 0) {
				positions[found++] = pos;
			}
		}
		return (found == locator.length) ? positions : null;
	}

	private int[] getErrorValues(int[] syndromes, int[] positions) {
		int errors = positions.length;
		int[][] equations = new int[errors][errors + 1];
		for (int i = 0; i < errors; ++i) {
			for (int j = 0; j < errors; ++j) {
				equations[i][j] = getLocation(positions[j], i + 1);
			}
			equations[i][errors] = syndromes[i];
		}
		return solve(equations);
	}

	// The first nibble of a codeword is the coefficient of x^14 and the last one of x^0.
	private int getLocation(int pos, int power) {
		int exponent = (CODEWORD_LENGTH - 1 - pos) * power % FIELD_ORDER;
		return exp[(exponent + FIELD_ORDER) % FIELD_ORDER];
	}

	// Solves the equations by Gaussian elimination, the last column is the right-hand side.
	// Returns null if there is no single solution.
	private int[] solve(int[][] equations) {
		int size = equations.length;
		for (int col = 0; col < size; ++col) {
			int pivot = col;
			while (pivot < size && equations[pivot][col] == 0) {
				++pivot;
			}
			if (pivot == size) {
				return null;
			}
			int[] row = equations[pivot];
			equations[pivot] = equations[col];
			equations[col] = row;

			int inverse = exp[(FIELD_ORDER - log[row[col]]) % FIELD_ORDER];
			for (int i = 0; i <= size; ++i) {
				row[i] = multiply(row[i], inverse);
			}
			for (int j = 0; j < size; ++j) {
				if (j == col) {
					continue;
				}
				int factor = equations[j][col];
				for (int i = 0; i <= size; ++i) {
					equations[j][i] ^= multiply(row[i], factor);
				}
			}
		}
		int[] solution = new int[size];
		for (int i = 0; i < size; ++i) {
			solution[i] = equations[i][size];
		}
		return solution;
	}

	private int multiply(int a, int b) {
		if (a == 0 || b == 0) {
			return 0;
		}
		return exp[(log[a] + log[b]) % FIELD_ORDER];
	}

	private boolean isAllZero(int[] values) {
		for (int i = 0; i < values.length; ++i) {
			if (values[i] != 0) {
				return false;
			}
		}
		return true;
	}
}

#!/usr/bin/env python3
"""Converts the tar1090-db aircraft list into the compact offline database bundled in the app.

Source data: https://github.com/wiedehopf/tar1090-db (csv branch, aircraft.csv.gz), which is
generated from the Mictronics aircraft database.

Usage:
    python3 -I tools/build_aircraft_db.py <aircraft.csv.gz> app/src/main/assets

Input lines:  icao;registration;typeCode;flags;typeDescription;year;owner;
Output files:
    aircraft_types.tsv   typeCode <TAB> typeDescription   (most common description per type)
    aircraft_data.bin    one record per aircraft, UTF-8, no separators between records:
                         registration;typeCode;flags;year;owner;descriptionOverride
    aircraft_index.idx   per aircraft, sorted by address: 3 bytes ICAO address + 4 bytes offset
                         into aircraft_data.bin (big endian), then one end sentinel entry.
"""
import collections
import gzip
import os
import struct
import sys


def main():
    source, out_dir = sys.argv[1], sys.argv[2]
    rows = {}
    with gzip.open(source, 'rt', encoding='utf-8', errors='replace') as f:
        for line in f:
            parts = line.rstrip('\n').split(';')
            if len(parts) < 7:
                continue
            icao, reg, type_code, flags, desc, year, owner = (p.strip() for p in parts[:7])
            try:
                address = int(icao, 16)
            except ValueError:
                continue
            if not 0 <= address < 0xFFFFFF:
                continue
            if not (reg or type_code or desc or owner):
                continue
            rows[address] = (reg, type_code, flags, desc, year, owner)

    by_type = collections.defaultdict(collections.Counter)
    for reg, type_code, flags, desc, year, owner in rows.values():
        if type_code and desc:
            by_type[type_code][desc] += 1
    types = {t: c.most_common(1)[0][0] for t, c in by_type.items()}

    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, 'aircraft_types.tsv'), 'w', encoding='utf-8') as f:
        for type_code in sorted(types):
            f.write(f'{type_code}\t{types[type_code]}\n')

    index = bytearray()
    data = bytearray()
    for address in sorted(rows):
        reg, type_code, flags, desc, year, owner = rows[address]
        override = '' if types.get(type_code) == desc else desc
        fields = [x.replace(';', ',') for x in (reg, type_code, flags, year, owner, override)]
        index += struct.pack('>I', address)[1:] + struct.pack('>I', len(data))
        data += ';'.join(fields).encode('utf-8')
    index += b'\xff\xff\xff' + struct.pack('>I', len(data))

    with open(os.path.join(out_dir, 'aircraft_data.bin'), 'wb') as f:
        f.write(data)
    with open(os.path.join(out_dir, 'aircraft_index.idx'), 'wb') as f:
        f.write(index)
    print(f'{len(rows)} aircraft, {len(types)} types, data {len(data)} bytes, index {len(index)} bytes')


if __name__ == '__main__':
    main()

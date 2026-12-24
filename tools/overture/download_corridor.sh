#!/bin/bash
# Download Overture Maps places for one rectangle, to test them as Meandr's place source.
# Needs DuckDB:  brew install duckdb
#
#   tools/overture/download_corridor.sh                          Atlanta to Nashville
#   tools/overture/download_corridor.sh NAME WEST SOUTH EAST NORTH
#
# Newest releases: https://docs.overturemaps.org/release-calendar/  (OVERTURE_RELEASE=... to use another)
set -euo pipefail

NAME=${1:-atl_nashville}
WEST=${2:--87.2}; SOUTH=${3:-33.5}; EAST=${4:--84.0}; NORTH=${5:-36.6}
RELEASE=${OVERTURE_RELEASE:-2026-12-16.0}
SOURCE=${OVERTURE_SOURCE:-s3://overturemaps-us-west-2/release/${RELEASE}/theme=places/type=place/*}

command -v duckdb >/dev/null || { echo "DuckDB is not installed. Run: brew install duckdb"; exit 1; }

cd "$(dirname "$0")/../.."
mkdir -p data/overture
OUT="data/overture/${NAME}.parquet"

echo "Downloading Overture ${RELEASE} places for ${NAME}. This can take several minutes."
duckdb -c "
INSTALL httpfs; LOAD httpfs;
SET s3_region = 'us-west-2';
COPY (
  SELECT * EXCLUDE (geometry), bbox.xmin AS lng, bbox.ymin AS lat
  FROM read_parquet('${SOURCE}')
  WHERE bbox.xmin BETWEEN ${WEST} AND ${EAST}
    AND bbox.ymin BETWEEN ${SOUTH} AND ${NORTH}
) TO '${OUT}.part' (FORMAT PARQUET, COMPRESSION ZSTD);
"
mv "${OUT}.part" "$OUT"
duckdb -c "SELECT count(*) AS places FROM '${OUT}';
SELECT names.primary AS name, basic_category, round(confidence, 2) AS confidence FROM '${OUT}'
WHERE regexp_matches(names.primary, 'country music hall of fame|grand ole opry|parthenon|fort negley|ryman auditorium', 'i')
ORDER BY confidence DESC LIMIT 25;"
echo "Saved ${OUT} ($(du -h "$OUT" | cut -f1))"

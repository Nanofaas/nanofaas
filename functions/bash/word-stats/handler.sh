#!/usr/bin/env bash
# Read one invocation. Tokens contain only letters and numbers, so one line
# can carry the limit and each subsequent line a single Unicode word.
set -euo pipefail

jq -r '
  .input | if type == "string" then {text: .} elif type == "object" then . else {} end
  | if (.text | type) != "string" or .text == "" then "missing"
    else
      (.topN | if type == "number" and isfinite then floor else 10 end),
      (.text | scan("[\\p{L}\\p{N}]+"))
    end
' | LC_ALL=C.UTF-8 awk 'NR == 1 {print; next} {print tolower($0)}' | jq -Rn '
  input as $limit | [inputs] as $words | ($words | length) as $count
  | if $limit == "missing" then {error: "Field \u0027text\u0027 is required and must be non-empty"}
    elif $count == 0 then {error: "No words found in input"}
    else
      ($words | group_by(.) | map({word: .[0], count: length})) as $groups
      | ([($groups | length), ([0, ($limit | tonumber)] | max)] | min) as $n
      | ($words | map(length) | add) as $total
      | {wordCount: $count, uniqueWords: ($groups | length),
         topWords: ($groups | sort_by(-.count, .word) | .[:$n]),
         averageWordLength: (((200 * $total + $count) / (2 * $count) | floor) / 100)}
    end
'

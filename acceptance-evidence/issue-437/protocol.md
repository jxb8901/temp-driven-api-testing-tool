# Three-version test protocol

The approved provisional release-blocking threshold is a p95 increase greater than 20% and greater than 100 ms in at least two rounds. Record errors, rejections, cancellation, cleanup, p50, throughput and resources independently. This is a screening criterion for release-owner review.

A is 428245caafb4e85d96b8fbf0d14da3852315cc80, B is 758d65e83fa6597523ba758d846a78e3718f5c4d and C is 66f68abbf4b941694b99c6806bd941da7a8ac45b. The same host, fixtures, 60-second warm-up, 240-second measurement, 1.3-second resource interval and 4-second arrival interval apply to each run. Each operation has 60 measured attempts. Execute three rounds in A-B-C, B-C-A and C-A-B order. Paired comparisons use runs from the same round. Preserve raw reports and observations and record all failures.

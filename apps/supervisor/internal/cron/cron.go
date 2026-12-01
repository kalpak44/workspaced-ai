// Package cron implements the shared five-field Vixie cron contract.
package cron

import (
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type Schedule struct {
	fields  [5]uint64
	andDays bool
}

func Parse(expression string) (*Schedule, error) {
	text := strings.ToUpper(strings.TrimSpace(expression))
	switch text {
	case "@YEARLY", "@ANNUALLY":
		text = "0 0 1 1 *"
	case "@MONTHLY":
		text = "0 0 1 * *"
	case "@WEEKLY":
		text = "0 0 * * 0"
	case "@DAILY", "@MIDNIGHT":
		text = "0 0 * * *"
	case "@HOURLY":
		text = "0 * * * *"
	}
	fields := strings.Fields(text)
	if len(fields) != 5 {
		return nil, errors.New("cron requires five fields")
	}
	s := &Schedule{andDays: strings.HasPrefix(fields[2], "*") || strings.HasPrefix(fields[4], "*")}
	lows, highs := [5]int{0, 0, 1, 1, 0}, [5]int{59, 23, 31, 12, 7}
	names := [5]string{"", "", "", "JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC", "SUN MON TUE WED THU FRI SAT"}
	pattern := regexp.MustCompile(`^(\*|[A-Z]{3}|[0-9]+)(?:-([A-Z]{3}|[0-9]+))?(?:/([0-9]+))?$`)
	for i, field := range fields {
		for _, part := range strings.Split(field, ",") {
			bits, err := parsePart(pattern, part, lows[i], highs[i], names[i])
			if err != nil {
				return nil, fmt.Errorf("cron field %d: %w", i+1, err)
			}
			s.fields[i] |= bits
		}
	}
	if s.fields[4]&(1<<7) != 0 {
		s.fields[4] = s.fields[4]&^(1<<7) | 1
	}
	return s, nil
}

func value(text, names string, low int) (int, error) {
	for i, name := range strings.Fields(names) {
		if text == name {
			return i + low, nil
		}
	}
	text = strings.TrimLeft(text, "0")
	if text == "" {
		text = "0"
	}
	n, err := strconv.Atoi(text)
	if err != nil {
		return 0, fmt.Errorf("invalid cron value: %w", err)
	}
	return n, nil
}

func parsePart(pattern *regexp.Regexp, part string, low, high int, names string) (uint64, error) {
	m := pattern.FindStringSubmatch(part)
	if m == nil {
		return 0, errors.New("invalid cron field")
	}
	step := 1
	if m[3] != "" {
		digits := strings.TrimLeft(m[3], "0")
		if digits == "" {
			return 0, errors.New("invalid cron step")
		}
		// Any step above the field's width selects only its first value.
		step = 64
		if len(digits) <= 2 {
			step, _ = strconv.Atoi(digits)
		}
	}
	first, last, err := bounds(m, low, high, names)
	if err != nil {
		return 0, err
	}
	var bits uint64
	for n := first; ; n += step {
		bits |= 1 << n
		if step > last-n {
			break
		}
	}
	return bits, nil
}

func bounds(m []string, low, high int, names string) (int, int, error) {
	if m[1] == "*" {
		if m[2] != "" {
			return 0, 0, errors.New("invalid wildcard range")
		}
		if high == 7 {
			high = 6
		}
		return low, high, nil
	}
	first, err := value(m[1], names, low)
	if err != nil {
		return 0, 0, err
	}
	last := first
	if m[3] != "" {
		last = high
	}
	if m[2] != "" {
		last, err = value(m[2], names, low)
	}
	if err != nil || first < low || first > last || last > high {
		return 0, 0, errors.New("cron field outside range")
	}
	return first, last, nil
}

func (s *Schedule) dayMatches(day time.Time) bool {
	dom := s.fields[2]&(1<<day.Day()) != 0
	dow := s.fields[4]&(1<<day.Weekday()) != 0
	days := dom || dow
	if s.andDays {
		days = dom && dow
	}
	return days && s.fields[3]&(1<<day.Month()) != 0
}

// offsets includes every zone interval that could contain a minute of this local date.
func offsets(day time.Time, zone *time.Location) []int {
	var result []int
	end := day.Add(48 * time.Hour)
	for at := day.Add(-48 * time.Hour); at.Before(end); {
		local := at.In(zone)
		_, offset := local.Zone()
		result = append(result, offset)
		_, next := local.ZoneBounds()
		if next.IsZero() || !next.After(at) {
			break
		}
		at = next
	}
	return result
}

// firstMinute round-trips wall time, skipping gaps and choosing the first fold.
func firstMinute(wall time.Time, zone *time.Location, offsets []int) time.Time {
	var first time.Time
	for _, offset := range offsets {
		candidate := wall.Add(-time.Duration(offset) * time.Second)
		local := candidate.In(zone)
		y, m, d := local.Date()
		if y == wall.Year() && m == wall.Month() && d == wall.Day() &&
			local.Hour() == wall.Hour() && local.Minute() == wall.Minute() && local.Second() == 0 &&
			(first.IsZero() || candidate.Before(first)) {
			first = candidate
		}
	}
	return first
}

// Matches accepts only the first real occurrence of a scheduled local minute.
func (s *Schedule) Matches(minute time.Time, zone *time.Location) bool {
	local := minute.In(zone)
	if local.Second() != 0 || local.Nanosecond() != 0 || !s.dayMatches(local) ||
		s.fields[0]&(1<<local.Minute()) == 0 || s.fields[1]&(1<<local.Hour()) == 0 {
		return false
	}
	wall := time.Date(local.Year(), local.Month(), local.Day(), local.Hour(), local.Minute(), 0, 0, time.UTC)
	return firstMinute(wall, zone, offsets(wall.Truncate(24*time.Hour), zone)).Equal(minute)
}

// Next returns the first scheduled instant strictly after after, or zero within eight years.
func (s *Schedule) Next(after time.Time, zone *time.Location) time.Time {
	local := after.In(zone)
	day := time.Date(local.Year(), local.Month(), local.Day(), 0, 0, 0, 0, time.UTC)
	end := day.AddDate(0, 0, 8*366)
	for ; day.Before(end); day = day.AddDate(0, 0, 1) {
		if !s.dayMatches(day) {
			continue
		}
		if next := s.nextOnDay(day, zone, after); !next.IsZero() {
			return next
		}
	}
	return time.Time{}
}

func (s *Schedule) nextOnDay(day time.Time, zone *time.Location, after time.Time) time.Time {
	zoneOffsets := offsets(day, zone)
	var next time.Time
	for hour := range 24 {
		if s.fields[1]&(1<<hour) == 0 {
			continue
		}
		for minute := range 60 {
			if s.fields[0]&(1<<minute) != 0 {
				candidate := firstMinute(day.Add(time.Duration(hour*60+minute)*time.Minute), zone, zoneOffsets)
				if candidate.After(after) && (next.IsZero() || candidate.Before(next)) {
					next = candidate
				}
			}
		}
	}
	return next
}

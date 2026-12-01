package cron

import (
	"encoding/json"
	"os"
	"testing"
	"time"
)

func TestSharedFixtures(t *testing.T) {
	data, err := os.ReadFile("../../../harness/fixtures/cron-cases.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases []struct {
		Name, Cron, Timezone, After, Next string
		Valid                             *bool
	}
	if err := json.Unmarshal(data, &cases); err != nil {
		t.Fatal(err)
	}
	for _, tc := range cases {
		t.Run(tc.Name, func(t *testing.T) {
			s, err := Parse(tc.Cron)
			if tc.Valid != nil && !*tc.Valid {
				if err == nil {
					t.Fatal("invalid cron accepted")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			zone, err := time.LoadLocation(tc.Timezone)
			if err != nil {
				t.Fatal(err)
			}
			after, err := time.Parse(time.RFC3339, tc.After)
			if err != nil {
				t.Fatal(err)
			}
			want, err := time.Parse(time.RFC3339, tc.Next)
			if err != nil {
				t.Fatal(err)
			}
			got := s.Next(after, zone)
			if !got.Equal(want) || !s.Matches(want, zone) {
				t.Fatalf("next=%s want=%s, matches=%v", got, want, s.Matches(want, zone))
			}
			// Every skipped real minute must also be rejected by the firing predicate.
			for minute := after.Truncate(time.Minute).Add(time.Minute); minute.Before(want) && minute.Before(after.Add(48*time.Hour)); minute = minute.Add(time.Minute) {
				if s.Matches(minute, zone) {
					t.Fatalf("unexpected due minute %s", minute)
				}
			}
		})
	}
}

func TestAdditionalGrammarAndHorizon(t *testing.T) {
	for _, expression := range []string{"@yearly", "@annually", "@monthly", "@weekly", "@midnight", "@hourly", "5/20 * * * *", "0 0 * JAN MON-SAT", "0 0 * * */2", "1/999999999999999999999999 * * * *", "000000000000001 * * * *"} {
		if _, err := Parse(expression); err != nil {
			t.Errorf("valid %q: %v", expression, err)
		}
	}
	for _, expression := range []string{"*-4 * * * *", "0 0 * FOO *", "0 0 * * JAN", "0 0 * * MON-SUN", "1/-2 * * * *", "1/2/3 * * * *", "+1 * * * *", "*/000 * * * *"} {
		if _, err := Parse(expression); err == nil {
			t.Errorf("invalid %q accepted", expression)
		}
	}
	s, err := Parse("0 0 29 2 *")
	if err != nil {
		t.Fatal(err)
	}
	after := time.Date(2096, 2, 29, 0, 0, 0, 0, time.UTC)
	if got := s.Next(after, time.UTC); !got.Equal(time.Date(2104, 2, 29, 0, 0, 0, 0, time.UTC)) {
		t.Fatalf("non-leap century: %s", got)
	}
	s, err = Parse("0 0 31 2 *")
	if err != nil || !s.Next(after, time.UTC).IsZero() {
		t.Fatal("impossible schedule must have no next run")
	}
}

//go:build !linux

package watch

type notifier struct{}

func newNotifier(string, string) (*notifier, error) { return &notifier{}, nil }
func (*notifier) Close()                            {}
func (*notifier) Poll() (bool, bool)                { return true, false }

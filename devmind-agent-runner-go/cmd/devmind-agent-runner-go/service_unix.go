//go:build linux || darwin

package main

import (
	"context"
	"errors"
)

func runService(_ string, _ func(context.Context) error) error {
	return errors.New("-service is only used by the Windows Service Control Manager")
}

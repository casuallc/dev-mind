package upgrade

import (
	"log"
	"os"
)

type upgradeLogger struct {
	*log.Logger
	file *os.File
}

func newUpgradeLogger(file *os.File) *upgradeLogger {
	return &upgradeLogger{Logger: log.New(file, "", log.LstdFlags|log.LUTC), file: file}
}

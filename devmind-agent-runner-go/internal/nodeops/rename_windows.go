package nodeops

import (
	"errors"
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
)

func renameExclusive(dir *os.File, from, to string) error {
	name, err := windows.NewNTUnicodeString(from)
	if err != nil {
		return err
	}
	handle := windows.Handle(dir.Fd())
	attrs := windows.OBJECT_ATTRIBUTES{RootDirectory: handle, ObjectName: name, Attributes: windows.OBJ_CASE_INSENSITIVE}
	attrs.Length = uint32(unsafe.Sizeof(attrs))
	var source windows.Handle
	var status windows.IO_STATUS_BLOCK
	if err := windows.NtCreateFile(&source, windows.DELETE|windows.SYNCHRONIZE, &attrs, &status,
		nil, 0, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE,
		windows.FILE_OPEN, windows.FILE_OPEN_REPARSE_POINT|windows.FILE_SYNCHRONOUS_IO_NONALERT, 0, 0); err != nil {
		return err
	}
	defer windows.CloseHandle(source)
	destination, err := windows.UTF16FromString(to)
	if err != nil {
		return err
	}
	// FILE_RENAME_INFORMATION, relative to the already-open parent handle.
	// ReplaceIfExists stays zero, so even a concurrent creator is preserved.
	var info struct {
		ReplaceIfExists uint32
		RootDirectory   windows.Handle
		FileNameLength  uint32
		FileName        [256]uint16
	}
	if len(destination) > len(info.FileName) {
		return errors.New("Windows destination name is too long")
	}
	info.RootDirectory = handle
	info.FileNameLength = uint32((len(destination) - 1) * 2)
	copy(info.FileName[:], destination)
	size := uint32(unsafe.Offsetof(info.FileName)) + info.FileNameLength
	return windows.NtSetInformationFile(source, &status, (*byte)(unsafe.Pointer(&info)), size, windows.FileRenameInformation)
}

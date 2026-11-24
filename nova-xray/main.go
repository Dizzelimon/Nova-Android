// Package main строит libnovaxray.so — отдельную c-shared библиотеку с
// VLESS/REALITY/XHTTP из вендоренного форка Xray-core.
//
// Почему отдельная библиотека, а не часть nova-core:
//
//   - gomobile всегда кладёт в .aar свой libgojni.so и классы пакета `go`,
//     поэтому две gomobile-библиотеки в одном APK конфликтуют;
//   - слить Xray в модуль nova-core нельзя: Xray тянет apernet/quic-go и
//     qpack v0.6.0, что ломает quic-go v0.55.0, а его апгрейд ломает
//     connect-ip-go, на котором держится MASQUE.
//
// Отдельный модуль решает обе проблемы: у него собственный граф зависимостей,
// а наружу торчит обычный C ABI.
package main

/*
#include <stdlib.h>

// Колбэк защиты сокета: Java-сторона вызывает VpnService.protect(fd).
// Без него исходящие соединения Xray заворачивались бы обратно в туннель.
typedef int (*nova_protect_fn)(int fd);

static int nova_invoke_protect(nova_protect_fn fn, int fd) {
    if (fn == NULL) {
        return 0;
    }
    return fn(fd);
}
*/
import "C"

import (
	"os"
	"strings"
	"sync"
	"syscall"
	"unsafe"

	core "github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/transport/internet"

	_ "nova-xray/registry"
)

var (
	mu                sync.Mutex
	instance          *core.Instance
	protect           C.nova_protect_fn
	protectorMu       sync.RWMutex
	registerProtector sync.Once
)

// Принимает указатель на C-функцию, которая передаёт fd в VpnService.protect.
// Передать 0, чтобы отключить.
//
//export NovaXraySetProtector
func NovaXraySetProtector(fn C.nova_protect_fn) {
	protectorMu.Lock()
	protect = fn
	protectorMu.Unlock()
	registerProtector.Do(func() {
		internet.RegisterDialerController(func(network, address string, conn syscall.RawConn) error {
			protectorMu.RLock()
			defer protectorMu.RUnlock()
			if protect == nil {
				return nil
			}
			return conn.Control(func(fd uintptr) {
				C.nova_invoke_protect(protect, C.int(fd))
			})
		})
	})
}

// Запускает ядро по конфигурации в формате Xray JSON.
// Возвращает пустую строку при успехе или текст ошибки. Строку освобождает
// вызывающая сторона через NovaXrayFree.
//
//export NovaXrayStart
func NovaXrayStart(configJSON *C.char) *C.char {
	return start(configJSON, "")
}

//export NovaXrayStartWithAssets
func NovaXrayStartWithAssets(configJSON, directory *C.char) *C.char {
	return start(configJSON, C.GoString(directory))
}

func start(configJSON *C.char, directory string) *C.char {
	mu.Lock()
	defer mu.Unlock()

	if instance != nil {
		return C.CString("xray already running")
	}

	if directory != "" {
		if err := os.Setenv("xray.location.asset", directory); err != nil {
			return C.CString("cannot set Xray asset directory")
		}
	}
	config, err := serial.LoadJSONConfig(strings.NewReader(C.GoString(configJSON)))
	if err != nil {
		return C.CString("config: " + err.Error())
	}
	started, err := core.New(config)
	if err != nil {
		return C.CString("new: " + err.Error())
	}
	if err := started.Start(); err != nil {
		started.Close()
		return C.CString("start: " + err.Error())
	}
	instance = started
	return C.CString("")
}

//export NovaXrayStop
func NovaXrayStop() {
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return
	}
	instance.Close()
	instance = nil
}

//export NovaXrayIsRunning
func NovaXrayIsRunning() C.int {
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return 0
	}
	return 1
}

//export NovaXrayVersion
func NovaXrayVersion() *C.char {
	return C.CString(core.Version())
}

//export NovaXrayFree
func NovaXrayFree(value *C.char) {
	if value != nil {
		C.free(unsafe.Pointer(value))
	}
}

func main() {}

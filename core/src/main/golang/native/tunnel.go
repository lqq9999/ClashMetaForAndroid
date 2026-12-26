package main

//#include "bridge.h"
import "C"

import (
	"unsafe"

	"cfa/native/app"
	"cfa/native/tunnel"
)

//export queryTunnelState
func queryTunnelState() *C.char {
	mode := tunnel.QueryMode()

	response := &struct {
		Mode string `json:"mode"`
	}{mode}

	return marshalJson(response)
}

//export queryNow
func queryNow(upload, download *C.uint64_t) {
	up, down := tunnel.Now()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryTotal
func queryTotal(upload, download *C.uint64_t) {
	up, down := tunnel.Total()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryGroupNames
func queryGroupNames(excludeNotSelectable C.int) *C.char {
	return marshalJson(tunnel.QueryProxyGroupNames(excludeNotSelectable != 0))
}

//export queryGroup
func queryGroup(name C.c_string, sortMode C.c_string) *C.char {
	n := C.GoString(name)
	s := C.GoString(sortMode)

	mode := tunnel.Default

	switch s {
	case "Title":
		mode = tunnel.Title
	case "Delay":
		mode = tunnel.Delay
	}

	response := tunnel.QueryProxyGroup(n, mode, app.SubtitlePattern())

	if response == nil {
		return nil
	}

	return marshalJson(response)
}

//export healthCheck
func healthCheck(completable unsafe.Pointer, name, url C.c_string, timeoutMs C.int) {
	go func(name, url string, timeoutMs int) {
		tunnel.HealthCheck(name, url, timeoutMs)

		C.complete(completable, nil)

		C.release_object(completable)
	}(C.GoString(name), C.GoString(url), int(timeoutMs))
}

//export healthCheckProxy
func healthCheckProxy(completable unsafe.Pointer, name, url C.c_string, timeoutMs C.int) {
	go func(name, url string, timeoutMs int) {
		tunnel.HealthCheckProxy(name, url, timeoutMs)

		C.complete(completable, nil)

		C.release_object(completable)
	}(C.GoString(name), C.GoString(url), int(timeoutMs))
}

//export healthCheckAll
func healthCheckAll() {
	tunnel.HealthCheckAll()
}

//export patchSelector
func patchSelector(selector, name C.c_string) C.int {
	s := C.GoString(selector)
	n := C.GoString(name)

	if tunnel.PatchSelector(s, n) {
		return 1
	}

	return 0
}

//export queryConnections
func queryConnections() *C.char {
	return marshalJson(tunnel.QueryConnections())
}

//export closeConnection
func closeConnection(id C.c_string) C.int {
	if tunnel.CloseConnection(C.GoString(id)) {
		return 1
	}

	return 0
}

//export closeConnectionsByHost
func closeConnectionsByHost(host, destinationIP C.c_string) C.int {
	return C.int(tunnel.CloseConnectionsByHost(C.GoString(host), C.GoString(destinationIP)))
}

//export queryExitGeo
func queryExitGeo(name C.c_string) *C.char {
	return marshalJson(tunnel.QueryExitGeo(C.GoString(name)))
}

//export queryProviders
func queryProviders() *C.char {
	return marshalJson(tunnel.QueryProviders())
}

//export updateProvider
func updateProvider(completable unsafe.Pointer, pType C.c_string, name C.c_string) {
	go func(pType, name string) {
		C.complete(completable, marshalString(tunnel.UpdateProvider(pType, name)))

		C.release_object(completable)
	}(C.GoString(pType), C.GoString(name))
}

//export suspend
func suspend(suspended C.int) {
	tunnel.Suspend(suspended != 0)
}

//export startSpeedTest
func startSpeedTest(name, url C.c_string, durationSec C.int) C.int {
	if tunnel.StartSpeedTest(C.GoString(name), C.GoString(url), int(durationSec)) {
		return 1
	}

	return 0
}

//export querySpeedTest
func querySpeedTest() *C.char {
	return marshalJson(tunnel.QuerySpeedTest())
}

//export cancelSpeedTest
func cancelSpeedTest() C.int {
	if tunnel.CancelSpeedTest() {
		return 1
	}

	return 0
}

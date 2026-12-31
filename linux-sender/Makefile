CC = gcc
CFLAGS = -O2 -Wall -Wextra $(shell pkg-config --cflags libusb-1.0 x11 xtst xrandr)
LIBUSB_LDFLAGS = $(shell pkg-config --libs libusb-1.0) -lpthread
X11_LDFLAGS = $(shell pkg-config --libs x11 xtst xrandr)

all: aoa_send control_server

aoa_send: aoa_send.c
	$(CC) $(CFLAGS) -o $@ $< $(LIBUSB_LDFLAGS)

control_server: control_server.c
	$(CC) $(CFLAGS) -o $@ $< $(X11_LDFLAGS)

clean:
	rm -f aoa_send control_server

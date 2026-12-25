FROM ubuntu:24.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    lightdm gir1.2-lightdm-1 accountsservice polkitd libpam-modules libpam-runtime \
    python3-gi python3 dbus dbus-x11 xvfb xauth x11-utils \
    jwm python3-xlib gir1.2-gtk-3.0 gir1.2-wnck-3.0 gir1.2-gstreamer-1.0 \
    gstreamer1.0-plugins-base gstreamer1.0-plugins-ugly fonts-dejavu-core && \
    apt-get clean

RUN useradd -m -s /bin/sh -u 1701 ultima-probe && \
    mkdir -p /usr/share/xgreeters /usr/share/xsessions && \
    printf '%s\n' '[LightDM]' 'start-default-seat=true' 'logind-check-graphical=false' \
        '[Seat:*]' 'xserver-command=/usr/bin/python3 -I /opt/ultima-lab/probe.py display' \
        'xserver-allow-tcp=false' 'greeter-session=ultima-probe' 'user-session=ultima-test-x11' \
        'allow-guest=false' 'greeter-allow-guest=false' > /etc/lightdm/lightdm.conf && \
    printf '%s\n' '[Desktop Entry]' 'Name=Ultima probe' 'Type=Application' \
        'Exec=/usr/bin/python3 -I /opt/ultima-lab/greeter.py' > /usr/share/xgreeters/ultima-probe.desktop && \
    printf '%s\n' '[Desktop Entry]' 'Name=Ultima test session' 'Type=Application' \
        'Exec=/usr/bin/python3 -I /opt/ultima-lab/probe.py session' > /usr/share/xsessions/ultima-test-x11.desktop

COPY kmp/platform/desktop/src/main/resources/app/ultima/platform/desktop/application_window.py /opt/ultima-lab/
COPY backend/scripts/lightdm-probe/probe.py backend/scripts/lightdm-probe/greeter.py /opt/ultima-lab/
ENTRYPOINT ["/usr/bin/python3", "-I", "-u", "/opt/ultima-lab/probe.py"]

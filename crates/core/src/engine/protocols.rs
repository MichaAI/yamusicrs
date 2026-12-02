use super::Engine;
use crate::protocol::Protocol;

impl Engine {
    pub fn start_protocols(&mut self) {
        self.start_lan();
        self.ynison_start();
    }

    pub fn protocol_enabled(&self, protocol: Protocol) -> bool {
        match protocol {
            Protocol::Lan => self.cfg.lan,
            Protocol::Ynison => self.cfg.ynison,
        }
    }

    pub fn protocol_status(&self, protocol: Protocol) -> String {
        match protocol {
            Protocol::Lan => self.lan_status(),
            Protocol::Ynison => self.ynison_label(),
        }
    }

    pub fn set_protocol(&mut self, protocol: Protocol, enabled: bool) {
        if enabled == self.protocol_enabled(protocol) {
            return;
        }
        match protocol {
            Protocol::Lan => {
                self.cfg.lan = enabled;
                self.cfg.save(&self.paths);
                if enabled {
                    self.start_lan();
                } else {
                    self.stop_lan();
                }
            }
            Protocol::Ynison => self.toggle_ynison(),
        }
    }
}

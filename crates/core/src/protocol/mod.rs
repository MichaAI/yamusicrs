//! Protocols exposed by the shared playback engine.

pub mod lan;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Protocol {
    Lan,
    Ynison,
}

impl Protocol {
    pub const ALL: [Self; 2] = [Self::Lan, Self::Ynison];

    pub fn id(self) -> &'static str {
        match self {
            Self::Lan => "lan",
            Self::Ynison => "ynison",
        }
    }

    pub fn title(self) -> &'static str {
        match self {
            Self::Lan => "Локальная сеть (libp2p)",
            Self::Ynison => "Ynison",
        }
    }

    pub fn description(self) -> &'static str {
        match self {
            Self::Lan => "Включите на обоих устройствах в одной сети и подтвердите сопряжение.",
            Self::Ynison => "Подключение к устройствам аккаунта через сервер Яндекс Музыки.",
        }
    }

    pub fn from_id(id: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|p| p.id() == id)
    }
}

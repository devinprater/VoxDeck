//! Battle.net TACT/CASC download engine, ported from DroidDeck's `stores/src/battlenet/`.
//! Installs or updates a Battle.net title from Blizzard's CDN into the folder layout the
//! Battle.net Agent writes, with no Battle.net client.

pub mod casc;
pub mod ffi;
pub mod install;
pub mod support;
pub mod tact;

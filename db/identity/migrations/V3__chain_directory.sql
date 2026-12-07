SET lock_timeout = '5s';
-- IDC-054 (CONS s7 M2): a Person can opt out of the chain directory. Set by the patient (through the Patient Access Edge) and read only when
-- a sibling clinic searches by phone, or by name and date of birth: an opted-out Person is never returned. Default false: the brand
-- profile (brands.chain_sharing_profile) and the privacy notice decide whether the directory exists at all.
ALTER TABLE identity.persons ADD COLUMN chain_directory_opt_out boolean NOT NULL DEFAULT false;

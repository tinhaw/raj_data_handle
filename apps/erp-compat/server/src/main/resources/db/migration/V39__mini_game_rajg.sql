-- Preserve existing raj codes. New mini-game plans store MMdd + rajg + four digits.
alter table erp_compat_redemption_code_issues alter column game_code type varchar(12);

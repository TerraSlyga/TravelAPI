use strict;
use warnings;

my $file = shift @ARGV or die "usage: patch-readonly-routing.pl <query_router.rs>\n";
local $/;
open(my $in, '<', $file) or die "cannot read $file: $!";
my $src = <$in>;
close($in);

my $replacement = <<'RUST';
StartTransaction { modes, .. } => {
                    // BEGIN READ ONLY may be served by a replica; any other BEGIN goes to the primary.
                    let read_only = modes.iter().any(|m| {
                        matches!(
                            m,
                            sqlparser::ast::TransactionMode::AccessMode(
                                sqlparser::ast::TransactionAccessMode::ReadOnly
                            )
                        )
                    });
                    self.active_role = if read_only && !visited_write_statement {
                        match self.primary_reads_enabled() {
                            false => Some(Role::Replica),
                            true => None,
                        }
                    } else {
                        Some(Role::Primary)
                    };
                    break;
                }
RUST
chomp($replacement);

my $count = ($src =~ s/StartTransaction \{ \.\. \} => \{\s*self\.active_role = Some\(Role::Primary\);\s*break;\s*\}/$replacement/);
die "pattern not found in $file\n" unless $count == 1;

open(my $out, '>', $file) or die "cannot write $file: $!";
print $out $src;
close($out);
print "patched $file\n";

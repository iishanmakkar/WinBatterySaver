# Read the machine's reported Smart App Control configuration.
$policy = Get-ItemProperty 'HKLM:\SYSTEM\CurrentControlSet\Control\CI\Policy' -Name VerifiedAndReputablePolicyState -ErrorAction SilentlyContinue
switch ($policy.VerifiedAndReputablePolicyState) {
    0 { 'Smart App Control is off.' }
    1 { 'Smart App Control is enforcing application policy.' }
    2 { 'Smart App Control is evaluating.' }
    default { 'Smart App Control status unavailable.' }
}

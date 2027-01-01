---
title: 1.5 Install with AWS
desc: Deploy a single-node Penpot instance in your AWS account using an AMI and CloudFormation.
---

# Install with AWS

Penpot Single-Node for AWS deploys Penpot in your AWS account using an Amazon Machine
Image (AMI) and AWS CloudFormation. The CloudFormation launch flow provisions one EC2
instance and an Application Load Balancer (ALB) for HTTPS, using the VPC and subnets
that you provide.

<p class="advice">
This deployment option will be available through AWS Marketplace once the product
listing is published. The steps below describe the customer deployment flow.
</p>

## What this deployment includes

The default deployment runs Penpot, PostgreSQL, and Valkey on a single EC2 instance.
The ALB provides HTTPS access. This setup is intended for evaluation, internal
collaboration, and controlled team use. It does not provide application or database
high availability.

The AMI and CloudFormation template are provided through the Marketplace product.
Customers do not need to build the AMI or create the template themselves.

## Requirements

Before launching the stack, prepare these resources in the AWS Region where the
Marketplace product is available:

- A VPC with DNS support and two public subnets in different Availability Zones.
- An EC2 key pair for host administration.
- A public domain name for Penpot.
- An issued ACM certificate in the same Region as the ALB.
- An SSM Parameter Store SecureString containing the Penpot secret key.
- The public IPv4 CIDR allowed to connect to SSH.

Restrict SSH access to trusted administrator addresses. Do not allow SSH from
`0.0.0.0/0`.

## Launch Penpot

1. Open Penpot Single-Node for AWS in AWS Marketplace and select the product version
   and Region.
2. Start the CloudFormation launch flow.
3. Select the VPC, the EC2 subnet, the ALB subnets, and the EC2 key pair.
4. Choose `https-alb` as the access mode.
5. Enter the public domain name and matching ACM certificate.
6. Set the SSH CIDR to the trusted administrator range.
7. Enter the name of the SSM SecureString parameter containing the Penpot secret.
8. Select the Penpot version and review the AWS resources and charges.
9. Create the stack.

Use the recommended values unless you have a documented need to change them:

| Setting | Recommended value |
|---|---|
| Access mode | `https-alb` |
| Instance type | `t3.medium` |
| Database | Local PostgreSQL on the EC2 instance |
| Cache | Local Valkey on the EC2 instance |
| SMTP | Disabled by default |

## Configure DNS and open Penpot

Wait for CloudFormation to finish and for the ALB target to become healthy. Create a
DNS alias or CNAME for your domain that points to the `LoadBalancerDnsName` stack
output. After DNS has propagated, open the `PenpotAccessUri` output in a browser.

## Updates and backups

Back up the local PostgreSQL data and verify the backup before upgrading Penpot or
performing an operation that can replace the EC2 instance. Follow the release-specific
upgrade instructions before changing the Penpot version.

The default deployment has one application host and local database and cache services.
It does not provide high availability. You are responsible for backups, recovery,
patching, access control, DNS, and AWS infrastructure charges.

Deleting the CloudFormation stack can remove AWS resources and data volumes. Export or
back up any data you need to keep before deleting the stack.
